package com.nexora.identity.service

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

@Service
class OtpService(
    private val redis: StringRedisTemplate,
    private val auditService: AuditService
) {

    fun generate(phone: String): String {
        val key = "otp:phone:${hash(phone)}"
        val ttlSec = 300L
        val cooldownKey = "otp:cooldown:${hash(phone)}"

        if (redis.hasKey(cooldownKey)) {
            auditService.recordSelfSealed(
                action = AuditService.Actions.OTP_INVALID,
                resourceType = AuditService.Resources.OTP,
                details = """{"phone":"${mask(phone)}","reason":"cooldown"}"""
            )
            throw RateLimitedException("Too many requests. Try again in a moment.")
        }

        val code = (100000..999999).random().toString()
        redis.opsForValue().set(key, code, ttlSec, TimeUnit.SECONDS)
        redis.opsForValue().set(cooldownKey, "1", 30, TimeUnit.SECONDS)

        auditService.recordSelfSealed(
            action = AuditService.Actions.OTP_SENT,
            resourceType = AuditService.Resources.OTP,
            details = """{"phone":"${mask(phone)}"}"""
        )

        return code
    }

    fun verify(phone: String, code: String): Boolean {
        val key = "otp:phone:${hash(phone)}"
        val stored = redis.opsForValue().get(key) ?: run {
            auditService.recordSelfSealed(
                action = AuditService.Actions.OTP_INVALID,
                resourceType = AuditService.Resources.OTP,
                details = """{"phone":"${mask(phone)}","reason":"no_pending_code"}"""
            )
            return false
        }

        return if (stored == code) {
            redis.delete(key)
            auditService.recordSelfSealed(
                action = AuditService.Actions.OTP_VERIFIED,
                resourceType = AuditService.Resources.OTP,
                details = """{"phone":"${mask(phone)}"}"""
            )
            true
        } else {
            auditService.recordSelfSealed(
                action = AuditService.Actions.OTP_INVALID,
                resourceType = AuditService.Resources.OTP,
                details = """{"phone":"${mask(phone)}","reason":"mismatch"}"""
            )
            false
        }
    }

    // ── Email activation codes (PENDING → ACTIVE). Same store + cooldown as
    //    phone OTPs, but scoped to the user's email; audit recording happens
    //    at the caller, which has the tenant context (users are known, unlike
    //    anonymous phone OTP requests). ─────────────────────────────────────
    fun generateEmail(email: String): String {
        val normalized = email.lowercase()
        val key = "otp:email:${hash(normalized)}"
        val cooldownKey = "otp:cooldown-email:${hash(normalized)}"

        if (redis.hasKey(cooldownKey)) {
            throw RateLimitedException("Too many requests. Try again in a moment.")
        }

        val code = (100000..999999).random().toString()
        redis.opsForValue().set(key, code, 300, TimeUnit.SECONDS)
        redis.opsForValue().set(cooldownKey, "1", 30, TimeUnit.SECONDS)

        return code
    }

    fun verifyEmail(email: String, code: String): Boolean {
        val key = "otp:email:${hash(email.lowercase())}"
        val stored = redis.opsForValue().get(key) ?: return false
        return if (stored == code) {
            redis.delete(key)
            true
        } else false
    }

    // ── Login codes (email → sign-in, no password). Separate key space from
    //    activation/phone OTPs; same 5-min TTL + 30s cooldown + masked audit. ─
    fun generateLoginCode(email: String): String {
        val normalized = email.lowercase()
        val key = "otp:login:${hash(normalized)}"
        val cooldownKey = "otp:cooldown-login:${hash(normalized)}"

        if (redis.hasKey(cooldownKey)) {
            throw RateLimitedException("Too many requests. Try again in a moment.")
        }

        val code = (100000..999999).random().toString()
        redis.opsForValue().set(key, code, 300, TimeUnit.SECONDS)
        redis.opsForValue().set(cooldownKey, "1", 30, TimeUnit.SECONDS)
        return code
    }

    fun verifyLoginCode(email: String, code: String): Boolean {
        val key = "otp:login:${hash(email.lowercase())}"
        val stored = redis.opsForValue().get(key) ?: return false
        return if (stored == code) {
            redis.delete(key)
            true
        } else false
    }

    /** Keep only the last 4 digits in the audit trail — never the full phone. */
    private fun mask(phone: String): String {
        val digits = phone.filter { it.isDigit() }
        return if (digits.length <= 4) "****" else "****${digits.takeLast(4)}"
    }

    private fun hash(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
