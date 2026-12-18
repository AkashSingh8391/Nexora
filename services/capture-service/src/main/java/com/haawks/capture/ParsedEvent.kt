package com.haawks.capture

/**
 * The parse result every Kafka listener returns:
 *  - [Ok] — the payload parsed to a usable event ([event] non-null);
 *  - [Malformed] — it did not (with the coarse [MalformedPayloadService.Reason]
 *    that drives the counter tag + log line).
 *
 * One shared shape so the "never drop silently" path (count + log + DLQ via
 * [MalformedPayloadService]) is wired IDENTICALLY at every consumer.
 */
sealed class Parsed<out E> {
    class Ok<E>(val event: E) : Parsed<E>()
    data class Malformed(val reason: MalformedPayloadService.Reason) : Parsed<Nothing>()
}
