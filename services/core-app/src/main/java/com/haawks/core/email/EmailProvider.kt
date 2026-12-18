package com.haawks.core.email

/**
 * The transport abstraction for sending an email. Keeps the outbox decoupled
 * from any one provider so an alternate (or an in-memory test sink) can be
 * swapped in. Implementations report whether the provider is actually usable
 * ([isEnabled]) so the dispatcher can stay idle when SMTP is not configured.
 */
interface EmailProvider {

    /** The provider is configured and able to deliver. False when disabled
     *  (e.g. local dev with no SMTP), and the dispatcher must then not
     *  attempt delivery. */
    fun isEnabled(): Boolean

    /**
     * Send one message. Implementations must not throw on a permanent
     * failure in a way that loses the message — the caller (dispatcher)
     * decides retry vs. permanent based on the returned result.
     *
     * @return a delivery result describing success or a classified failure.
     */
    fun send(to: String, subject: String, html: String, text: String): DeliveryResult
}

/**
 * A classified delivery outcome. [transient] failures (timeouts, 5xx,
 * throttling) should be retried with backoff; [permanent] failures (bad
 * address, rejected by provider, auth) must not be retried.
 */
sealed class DeliveryResult {
    object Sent : DeliveryResult()
    data class Failed(val permanent: Boolean, val message: String) : DeliveryResult()
}
