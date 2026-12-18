package com.haawks.identity.service

import com.haawks.identity.config.OtpProperties
import com.haawks.identity.email.OtpEmailSender
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Email-verification OTP module: 6-digit codes delivered over SMTP.
 *
 * Storage model (Redis):
 *   identity:otp:email:<sha256(email)>      → SHA-256(code)        TTL 5 min
 *   identity:otp:attempts:<sha256(email)>   → remaining attempts   TTL 5 min
 *   identity:otp:cooldown:<sha256(email)>   → "1"                  TTL 60 s
 *
 * Only the code HASH is ever stored — the plaintext 6-digit code lives in
 * memory for the one send call and in the email body; Redis and logs see
 * nothing that lets an attacker replay or guess. A wrong verification
 * decrements the attempt counter; at zero the code and its keys are
 * invalidated (max 5 attempts total). A resend is refused while the 60 s
 * cooldown key is live (clean 429 → RateLimitedException).
 *
 * This is the EMAIL-VERIFICATION path only (user.emailVerified +
 * PENDING → ACTIVE). The Firm Admin member-approval gate (PENDING_APPROVAL)
 * stays a separate, untouched flow — an approval-pending user can receive
 * and verify an OTP but the activation flip is refused until their Firm
 * Admin approves them.
 */
@Service
class EmailOtpService(
    private val redis: StringRedisTemplate,
    private val sender: OtpEmailSender,
    private val props: OtpProperties,
    private val auditService: AuditService
) {

    private val log = LoggerFactory.getLogger(EmailOtpService::class.java)
    private val random = SecureRandom()

    fun isEnabled(): Boolean = props.enabled && sender.isEnabled()

    /**
     * Issue + deliver one code. [email] is normalized lowercase here.
     *
     * @throws IllegalStateException when the module is not configured
     *   (disabled flag or no usable SMTP sender) — a clean "not configured",
     *   not a transport failure.
     */
    fun send(email: String): OtpIssued {
        require(isEnabled()) { "Email verification is not configured for this deployment" }
        val normalized = email.lowercase()
        val idKey = "identity:otp:email:${digest(normalized)}"
        val cooldownKey = "identity:otp:cooldown:${digest(normalized)}"

        if (redis.hasKey(cooldownKey)) {
            throw RateLimitedException(
                "Please wait before requesting another code. Try again in a moment."
            )
        }

        val code = generateCode()
        redis.opsForValue().set(idKey, digest(code), props.ttlSec, TimeUnit.SECONDS)
        redis.opsForValue().set(
            "identity:otp:attempts:${digest(normalized)}",
            props.maxAttempts.toString(),
            props.ttlSec,
            TimeUnit.SECONDS
        )
        redis.opsForValue().set(cooldownKey, "1", props.resendCooldownSec, TimeUnit.SECONDS)

        val result = sender.send(normalized, "Your Haawks Decloud verification code", otpBody(code))
        auditService.recordSelfSealed(
            action = AuditService.Actions.EMAIL_CODE_SENT,
            resourceType = AuditService.Resources.OTP,
            details = """{"email":"${mask(normalized)}","sent":${result is com.haawks.identity.email.DeliveryResult.Sent}}"""
        )
        when (result) {
            is com.haawks.identity.email.DeliveryResult.Sent ->
                return OtpIssued(masked = mask(normalized), expiresInSeconds = props.ttlSec)
            is com.haawks.identity.email.DeliveryResult.Failed -> {
                // Keep the code usable if delivery was transient (retry via resend
                // after cooldown); a permanent failure means no retry will help.
                val message =
                    if (result.permanent)
                        "Email delivery was rejected. Please contact support."
                    else
                        "Email could not be delivered right now. Try resending in a moment."
                log.warn("OTP mail to {} failed (permanent={}): {}", normalized, result.permanent, result.message)
                throw IllegalStateException(message)
            }
        }
    }

    /**
     * Verify [code] for [email]. On success the caller performs the
     * PostgreSQL update (user.email_verified + PENDING → ACTIVE); the keys
     * are cleared here so a verified code can never be replayed.
     *
     * @throws RateLimitedException when the code is missing/expired or the
     *   attempt budget is exhausted.
     * @throws IllegalArgumentException on a wrong code (budget decremented).
     */
    fun verify(email: String, code: String) {
        val normalized = email.lowercase()
        val idKey = "identity:otp:email:${digest(normalized)}"
        val attemptsKey = "identity:otp:attempts:${digest(normalized)}"
        val attemptsRaw = redis.opsForValue().get(attemptsKey)
            ?: throw RateLimitedException("No verification code is pending for this email. Request a new one.")

        if (attemptsRaw == "0") {
            // Budget exhausted — force a fresh send.
            redis.delete(idKey); redis.delete(attemptsKey)
            throw RateLimitedException("Too many incorrect attempts. Request a new code.")
        }

        val stored = redis.opsForValue().get(idKey)
            ?: throw RateLimitedException("No verification code is pending for this email. Request a new one.")

        if (stored == digest(code)) {
            redis.delete(idKey); redis.delete(attemptsKey)
            auditService.recordSelfSealed(
                action = AuditService.Actions.EMAIL_VERIFIED,
                resourceType = AuditService.Resources.OTP,
                details = """{"email":"${mask(normalized)}"}"""
            )
            return
        }

        val remaining = (attemptsRaw.toLong() - 1).coerceAtLeast(0)
        redis.opsForValue().set(attemptsKey, remaining.toString(), props.ttlSec, TimeUnit.SECONDS)
        auditService.recordSelfSealed(
            action = AuditService.Actions.OTP_INVALID,
            resourceType = AuditService.Resources.OTP,
            details = """{"email":"${mask(normalized)}","reason":"mismatch","remaining":$remaining}"""
        )
        throw IllegalArgumentException("Invalid or expired code")
    }

    private fun otpBody(code: String): String =
        """
        |You are receiving this email because verification was requested for your Haawks Decloud account.
        |
        |Your verification code is: $code
        |
        |It expires in ${props.ttlSec / 60} minutes. If you didn't request this, you can safely ignore this email.
        """.trimMargin()

    private fun generateCode(): String = (0 until 6).joinToString("") { random.nextInt(10).toString() }

    private fun mask(email: String): String =
        "${email.take(1)}***@${email.substringAfter('@', "")}"

    private fun digest(raw: String): String {
        val d = MessageDigest.getInstance("SHA-256")
        return d.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Send outcome: where the code went + its validity window. The
     *  plaintext code is intentionally NOT part of the response — it was
     *  already delivered in the email body and must not be echoed to any
     *  client or logged. */
    data class OtpIssued(
        val masked: String,
        val expiresInSeconds: Long
    )
}
