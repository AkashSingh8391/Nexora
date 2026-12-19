package com.nexora.identity.service

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OtpServiceTest {

    private fun noAudit(): AuditService = mockk(relaxed = true)

    @Test
    fun `generates and verifies OTP`() {
        val service = OtpService(inMemoryRedis(), noAudit())

        val code = service.generate("+447700900123")
        assertTrue(service.verify("+447700900123", code), "should verify correct code")
        assertFalse(service.verify("+447700900123", "000000"), "should reject wrong code")
        assertFalse(service.verify("+447700900123", code), "should not reuse consumed OTP")
    }

    @Test
    fun `rate-limits duplicate sends`() {
        val service = OtpService(inMemoryRedis(), noAudit())

        service.generate("+447700900456")
        val ex = assertThrows<RateLimitedException> {
            service.generate("+447700900456")
        }
        assertTrue(ex.message?.contains("Too many requests") == true)
    }

    /**
     * StringRedisTemplate backed by a plain in-memory map, so no Redis is needed.
     * OtpService only touches hasKey, delete and opsForValue().set/get.
     */
    private fun inMemoryRedis(): StringRedisTemplate {
        val store = linkedMapOf<String, String>()
        val valueOps = mockk<ValueOperations<String, String>>(relaxed = true)
        val template = mockk<StringRedisTemplate>()

        every { template.opsForValue() } returns valueOps
        every { template.hasKey(any()) } answers { store.containsKey(firstArg()) }
        every { template.delete(any<String>()) } answers { store.remove(firstArg()) != null }
        every { valueOps.get(any()) } answers { store[firstArg()] }
        // set(key, value, timeout, unit) — keep the same store, ignore the TTL
        // so the test stays deterministic.
        every { valueOps.set(any(), any(), any(), any()) } answers {
            store[firstArg()] = secondArg()
        }

        return template
    }
}
