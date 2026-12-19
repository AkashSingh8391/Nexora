package com.nexora.identity.email

/**
 * Transport abstraction for OTP email delivery. Mirrors core-app's
 * `EmailProvider` pattern so the identity-service OTP module stays decoupled
 * from any one provider — an alternate sender (SES API, an in-memory test
 * sink) can be swapped in without touching the OTP flow. Implementations
 * report [isEnabled] so callers can fail fast (clean 429s) when SMTP is
 * not configured instead of throwing transport errors mid-request.
 */
interface OtpEmailSender {

    /** True when the provider is configured and able to deliver. */
    fun isEnabled(): Boolean

    /**
     * Send a plain-text message. Implementations must NOT throw for a
     * permanent failure — they report it via [DeliveryResult.Failed] so the
     * OTP store can keep its cooldown/attempts bookkeeping intact.
     *
     * @return a classified delivery outcome (success, permanent or transient failure).
     */
    fun send(to: String, subject: String, body: String): DeliveryResult
}

/** A classified delivery outcome for OTP mail. */
sealed class DeliveryResult {
    object Sent : DeliveryResult()
    data class Failed(val permanent: Boolean, val message: String) : DeliveryResult()
}
