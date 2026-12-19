package com.nexora.connector.cred

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import javax.crypto.spec.SecretKeySpec

/**
 * The at-rest credential envelope (V32 `credential_envelope` column):
 * seal/open round-trip, IV uniqueness, foreign-key / malformed rejection,
 * and the no-plaintext-fallback key rule (a missing/short key disables
 * sealing entirely — connect-time surfaces a clean configuration failure
 * instead of storing a plaintext token).
 */
class CredentialEnvelopeTest {

    private val key32 = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    private val otherKey = SecretKeySpec(ByteArray(32) { 9 }, "AES")

    @Test
    fun `seal then open round-trips the plaintext`() {
        val envelope = CredentialEnvelope.seal(key32, "provider-token-abc123")
        assertEquals("provider-token-abc123", CredentialEnvelope.open(key32, envelope).getOrThrow())
        // The envelope is base64 ciphertext — the plaintext must not appear in it.
        assertTrue(!envelope.contains("provider-token"))
    }

    @Test
    fun `seal is fresh-IV — two seals of the same plaintext differ`() {
        val a = CredentialEnvelope.seal(key32, "same")
        val b = CredentialEnvelope.seal(key32, "same")
        assertNotEquals(a, b)
    }

    @Test
    fun `opening with a foreign key fails cleanly — no plaintext, no throw`() {
        val envelope = CredentialEnvelope.seal(key32, "secret")
        val result = CredentialEnvelope.open(otherKey, envelope)
        assertTrue(result.isFailure)
    }

    @Test
    fun `malformed envelopes fail cleanly`() {
        assertTrue(CredentialEnvelope.open(key32, "not-base64-!!").isFailure)
        assertTrue(CredentialEnvelope.open(key32, java.util.Base64.getEncoder().encodeToString(ByteArray(4))).isFailure)
    }

    @Test
    fun `keyFrom — 16 and 32 byte base64 keys are valid, anything else is null`() {
        val b64 = java.util.Base64.getEncoder()
        assertEquals(16, CredentialEnvelope.keyFrom(b64.encodeToString(ByteArray(16)))!!.getEncoded().size)
        assertEquals(32, CredentialEnvelope.keyFrom(b64.encodeToString(ByteArray(32)))!!.getEncoded().size)
        assertNull(CredentialEnvelope.keyFrom(null), "blank key → disabled")
        assertNull(CredentialEnvelope.keyFrom("no-base64!!!"))
        assertNull(CredentialEnvelope.keyFrom(b64.encodeToString(ByteArray(7))), "wrong size → disabled")
    }
}
