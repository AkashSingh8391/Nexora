package com.nexora.connector.cred

import org.slf4j.LoggerFactory
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The encrypted-at-rest envelope for a connector credential token
 * (V32 `public.connector_connections.credential_envelope`).
 *
 * The "never store provider credentials in plaintext" rule is structural,
 * not a code-review promise: this is the ONLY class that knows how to make
 * a token live, and it only ever produces/consumes base64 ciphertext.
 * The registry store (and every read path) sees the envelope string and
 * nothing else — a DB dump can never yield a usable credential.
 *
 * Format: `base64( IV(12) || AES-GCM(tag 128) ciphertext )`, one random IV
 * per seal (never reused). The key is a deployment secret (32 bytes,
 * base64, `CONNECTOR_CREDENTIAL_KEY` env) — same posture as the identity
 * JWT secret: absent/short key → sealing is disabled and connect-time
 * reports a clean configuration failure instead of writing a plaintext
 * column.
 */
object CredentialEnvelope {
    private val log = LoggerFactory.getLogger(CredentialEnvelope::class.java)
    private val random = SecureRandom()

    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val GCM_BITS = 128

    /** The deployment key (16- or 32-byte base64). null/short = envelope disabled. */
    fun keyFrom(raw: String?): SecretKeySpec? {
        if (raw.isNullOrBlank()) return null
        val decoded = runCatching { java.util.Base64.getDecoder().decode(raw) }.getOrNull() ?: return null
        return when {
            decoded.size == 16 -> SecretKeySpec(decoded, "AES")
            decoded.size == 32 -> SecretKeySpec(decoded, "AES")
            else -> {
                log.error("credential envelope key is {} bytes (16 or 32 required) — sealing disabled", decoded.size)
                null
            }
        }
    }

    /** Seal [plaintext] under [key]. A missing key fails closed (never a
     *  plaintext fallback — that would defeat the envelope). */
    fun seal(key: SecretKeySpec, plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORM)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_BITS, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return java.util.Base64.getEncoder().encodeToString(iv + ct)
    }

    /** Open an envelope; a malformed/foreign-key result is a clean Failure,
     *  never a stack trace carrying the plaintext. */
    fun open(key: SecretKeySpec, envelope: String): Result<String> = runCatching {
        val raw = java.util.Base64.getDecoder().decode(envelope)
        require(raw.size > IV_BYTES + 1) { "envelope too short" }
        val iv = raw.copyOfRange(0, IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_BITS, iv))
        cipher.doFinal(raw, IV_BYTES, raw.size - IV_BYTES).toString(Charsets.UTF_8)
    }
}
