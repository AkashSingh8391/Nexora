package com.nexora.identity.service

import com.nexora.identity.config.OtpProperties
import com.nexora.identity.email.DeliveryResult
import com.nexora.identity.email.OtpEmailSender
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Service-level guard for the forgot-password email body (regression: the
 * reset email once carried NO code — it said "enter the 6-digit code" but
 * the generated code was never interpolated into the body, so users could
 * never complete a reset). These tests prove the emailed body contains the
 * EXACT code that verify() will accept.
 */
class PasswordResetOtpServiceTest {

    @Test
    fun `email body carries the exact code verify accepts`() {
        val store = linkedMapOf<String, String>()
        val (redis, sender) = fixtures(store)
        val bodies = @Suppress("UNCHECKED_CAST") bodies

        val service = PasswordResetOtpService(
            redis, sender, OtpProperties(enabled = true, ttlSec = 300),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
        )

        val issued = service.send("owner@nexora.test")
        assertEquals_mask(issued)

        // The emailed body must embed the plaintext 6-digit code.
        val body = bodies.single()
        val code = Regex("Your code: (\\d{6})").find(body)?.groupValues?.get(1)
            ?: fail("reset email body carries no 6-digit code:\n$body")

        // …and that code must be the one verify() will accept — i.e. its
        // SHA-256 equals what send() stored in Redis for this email.
        val idKey = "identity:otp:password-reset:${sha256("owner@nexora.test")}"
        val stored = store[idKey] ?: fail("no pending code stored in Redis under $idKey")
        assertTrue(stored == sha256(code), "emailed code does not match the stored hash — verify would reject it")

        // The attempts budget + resend cooldown live in their own keys,
        // mirroring the service's <ns>:attempts:<sha256(email)> / <ns>:cooldown:<sha256(email)>
        // (PasswordResetOtpService.attemptsKey / cooldownKey).
        val digest = idKey.removePrefix("identity:otp:password-reset:")
        assertTrue(store.containsKey("identity:otp:password-reset:attempts:$digest"), "attempts counter not stored")
        assertTrue(store.containsKey("identity:otp:password-reset:cooldown:$digest"), "cooldown not stored")
    }

    @Test
    fun `second send within cooldown is refused`() {
        val store = linkedMapOf<String, String>()
        val (redis, sender) = fixtures(store)

        val service = PasswordResetOtpService(
            redis, sender, OtpProperties(enabled = true, ttlSec = 300, resendCooldownSec = 60),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
        )
        service.send("owner@nexora.test")
        try {
            service.send("owner@nexora.test")
            fail("cooldown did not refuse the second send")
        } catch (e: RateLimitedException) {
            assertTrue(e.message?.contains("wait") == true, "unexpected message: ${e.message}")
        }
    }

    @Test
    fun `send is refused when the module is disabled`() {
        val (redis, sender) = fixtures(linkedMapOf())
        val service = PasswordResetOtpService(
            redis, sender, OtpProperties(enabled = false),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
        )
        try {
            service.send("owner@nexora.test")
            fail("disabled module still sent a code")
        } catch (e: IllegalArgumentException) {
            // expected — "Password reset is not configured for this deployment"
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────
    private var bodies: MutableList<String> = mutableListOf()

    private fun fixtures(store: LinkedHashMap<String, String>, varargBodies: MutableList<String> = mutableListOf()):
        Pair<StringRedisTemplate, OtpEmailSender> {
        bodies = varargBodies
        val valueOps = mockk<ValueOperations<String, String>>(relaxed = true)
        val redis = mockk<StringRedisTemplate>()
        every { redis.opsForValue() } returns valueOps
        every { redis.hasKey(any()) } answers { store.containsKey(firstArg()) }
        every { valueOps.set(any(), any(), any(), any()) } answers { store[firstArg()] = secondArg() }

        val sender = mockk<OtpEmailSender> {
            every { isEnabled() } returns true
            every { send(any(), any(), any()) } answers {
                bodies.add(thirdArg())
                DeliveryResult.Sent
            }
        }
        return Pair(redis, sender)
    }

    private fun assertEquals_mask(issued: PasswordResetOtpService.OtpIssued) {
        assertTrue(issued.masked == "o***@nexora.test", "mask changed: ${issued.masked}")
        assertTrue(issued.expiresInSeconds == 300L, "ttl not surfaced: ${issued.expiresInSeconds}")
    }

    private fun sha256(raw: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        return d.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
