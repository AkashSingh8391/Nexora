package com.haawks.identity.service

import com.haawks.identity.config.OtpProperties
import com.haawks.identity.email.DeliveryResult
import com.haawks.identity.email.OtpEmailSender
import com.haawks.identity.repository.SessionRepository
import com.haawks.identity.repository.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Forgot-password OTP module (PRD §5.5: "reset via email OTP").
 *
 * A user who loses their password proves possession of their inbox instead
 * of the old password: a 6-digit code is delivered over SMTP to their firm
 * email, and verifying it authorises a password reset for THAT email — no
 * current-password proof (which is the whole point of a reset). Mirrors
 * [EmailOtpService]'s Redis model in its own `password-reset` namespace so
 * the two flows never share codes, attempt budgets, or cooldowns:
 *
 *   identity:otp:password-reset:<sha256(email)>              → SHA-256(code)  TTL 5 min
 *   identity:otp:password-reset:attempts:<sha256(email)>     → remaining      TTL 5 min
 *   identity:otp:password-reset:cooldown:<sha256(email)>    → "1"            TTL 60 s
 *
 * Only the code HASH is ever stored — the plaintext code lives in memory
 * for the one send call and in the email body. A wrong verification
 * decrements the attempt counter; at zero the code is invalidated (max 5
 * attempts total). A resend is refused while the 60 s cooldown key is live
 * (clean 429 → [RateLimitedException], mapped by [GlobalExceptionHandler]).
 *
 * Tenant binding happens in [verify] via [TenantContextBinder] using the
 * user captured on the pre-tenant lookup, BEFORE the scoped repository call —
 * so the reset lands on THIS tenant's user, never a same-address user in
 * another tenant. Unknown emails are rejected explicitly ("No account found
 * for this email") — unlike [OtpService]'s blind-send login-code flow, the
 * reset path must not act on addresses with no account.
 *
 * Module availability reuses the email-OTP switch + sender check
 * ([OtpProperties.enabled], [OtpEmailSender.isEnabled]): the reset code
 * travels the same SMTP path, and a deployment without SMTP gets a clean
 * 400 ("not configured") instead of a boot failure.
 */
@Service
class PasswordResetOtpService(
    private val redis: StringRedisTemplate,
    private val sender: OtpEmailSender,
    private val props: OtpProperties,
    private val auditService: AuditService,
    private val userRepository: UserRepository,
    private val sessionRepository: SessionRepository,
    private val binder: TenantContextBinder
) {
    private val log = LoggerFactory.getLogger(PasswordResetOtpService::class.java)
    private val random = SecureRandom()
    private val passwordEncoder = BCryptPasswordEncoder()

    private fun isEnabled(): Boolean = props.enabled && sender.isEnabled()

    /** Issue + deliver one reset code to [email]. The address is accepted
     *  without a user check here (the login-code flow's blind-send UX);
     *  the account gate happens at [verify] where tenant binding is possible. */
    fun send(email: String): OtpIssued {
        require(isEnabled()) { "Password reset is not configured for this deployment" }
        val normalized = email.lowercase()
        if (redis.hasKey(cooldownKey(normalized))) {
            throw RateLimitedException(
                "Please wait before requesting another code. Try again in a moment."
            )
        }
        val code = generateCode()
        redis.opsForValue().set(idKey(normalized), digest(code), props.ttlSec, TimeUnit.SECONDS)
        redis.opsForValue().set(attemptsKey(normalized), props.maxAttempts.toString(), props.ttlSec, TimeUnit.SECONDS)
        redis.opsForValue().set(cooldownKey(normalized), "1", props.resendCooldownSec, TimeUnit.SECONDS)

        val result = sender.send(normalized, "Reset your Haawks Decloud password", resetBody(code))
        auditService.recordSelfSealed(
            action = AuditService.Actions.EMAIL_CODE_SENT,
            resourceType = AuditService.Resources.OTP,
            details = """{"email":"${mask(normalized)}","kind":"password_reset","sent":${result is DeliveryResult.Sent}}"""
        )
        if (result is DeliveryResult.Failed) {
            // The code is still live in Redis — a transient delivery failure
            // can be retried after the cooldown; a permanent one won't help.
            log.warn("password-reset mail to {} failed (permanent={}): {}", normalized, result.permanent, result.message)
        }
        return OtpIssued(masked = mask(normalized), expiresInSeconds = props.ttlSec)
    }

    /**
     * Verify [code] for [email]; on success resets the account's password to
     * [newPassword] (BCrypt) and revokes every refresh session, so any
     * stolen refresh token from before the reset dies (same behaviour as
     * [AuthService.changePassword]).
     *
     * @throws RateLimitedException when no code is pending, the code
     *   expired, or the attempt budget is exhausted.
     * @throws IllegalArgumentException when the code is wrong (budget
     *   decremented) or the email has no account.
     * @throws IllegalStateException when the account is suspended.
     */
    fun verify(email: String, code: String, newPassword: String) {
        val normalized = email.lowercase()
        val idK = idKey(normalized)
        val attemptsK = attemptsKey(normalized)
        val attemptsRaw = redis.opsForValue().get(attemptsK)
            ?: throw RateLimitedException("No reset code is pending for this email. Request a new one.")
        if (attemptsRaw == "0") {
            redis.delete(idK); redis.delete(attemptsK)
            throw RateLimitedException("Too many incorrect attempts. Request a new code.")
        }
        val stored = redis.opsForValue().get(idK)
            ?: throw RateLimitedException("No reset code is pending for this email. Request a new one.")
        if (stored != digest(code)) {
            val remaining = (attemptsRaw.toLong() - 1).coerceAtLeast(0)
            redis.opsForValue().set(attemptsK, remaining.toString(), props.ttlSec, TimeUnit.SECONDS)
            auditService.recordSelfSealed(
                action = AuditService.Actions.OTP_INVALID,
                resourceType = AuditService.Resources.OTP,
                details = """{"email":"${mask(normalized)}","kind":"password_reset","reason":"mismatch","remaining":$remaining}"""
            )
            throw IllegalArgumentException("Invalid or expired code")
        }
        redis.delete(idK); redis.delete(attemptsK)

        // Pre-tenant lookup by email, then bind the tenant BEFORE the scoped
        // write (mirrors OtpService.verify's capture-then-bind contract).
        val captured = userRepository.findByEmailAndDeletedAtIsNull(normalized)
            ?: throw IllegalArgumentException("No account found for this email")
        binder.bindAuthUserId(captured.id.toString())
        try {
            binder.bindTenant(captured.tenantId.toString(), captured.firmId.toString())
            val user = userRepository.findByEmailAndDeletedAtIsNull(normalized)
                ?: throw IllegalArgumentException("No account found for this email")
            if (user.status == "SUSPENDED") {
                throw IllegalStateException("Account suspended")
            }
            user.passwordHash = passwordEncoder.encode(newPassword)
            user.mustChangePassword = false
            user.updatedAt = Instant.now()
            userRepository.save(user)

            // Invalidate all refresh sessions so other devices re-authenticate
            // with the new password (self-service analogue of changePassword).
            val revoked = sessionRepository.revokeAllForUser(captured.id, Instant.now())
            auditService.record(
                tenantId = captured.tenantId,
                firmId = captured.firmId,
                action = AuditService.Actions.PASSWORD_RESET,
                resourceType = AuditService.Resources.USER,
                actorUserId = captured.id,
                resourceId = captured.id,
                details = """{"via":"email_otp","revoked_sessions":$revoked}"""
            )
        } finally {
            binder.clear()
        }
    }

    private fun resetBody(code: String) =
        """
        |You are receiving this email because a password reset was requested for your Haawks Decloud account.
        |
        |Enter the 6-digit code on the reset screen to choose a new password.
        |
        |Your code: $code
        |
        |The code expires in ${props.ttlSec / 60} minutes. If you didn't request this, you can safely ignore this email.
        """.trimMargin()

    private fun generateCode(): String = (0 until 6).joinToString("") { random.nextInt(10).toString() }

    private fun mask(email: String): String =
        "${email.take(1)}***@${email.substringAfter('@', "")}"

    private fun digest(raw: String): String {
        val d = MessageDigest.getInstance("SHA-256")
        return d.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun idKey(email: String) = "identity:otp:password-reset:${digest(email)}"
    private fun attemptsKey(email: String) = "identity:otp:password-reset:attempts:${digest(email)}"
    private fun cooldownKey(email: String) = "identity:otp:password-reset:cooldown:${digest(email)}"

    /** Send outcome — mirrors [EmailOtpService.OtpIssued]. The plaintext
     *  code is not part of the response; it was delivered by email only
     *  and must not be echoed to any client or logged. */
    data class OtpIssued(
        val masked: String,
        val expiresInSeconds: Long
    )
}
