package com.haawks.core.email

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `haawks.email.*` / `haawks.outbox.*` — invitation email delivery.
 *
 * Every value is env-var driven (see application.yml); the default state is
 * INTENTIONALLY disabled so local development boots without any SMTP
 * provider or credentials. When enabled, the SMTP connection settings come
 * from the `spring.mail.*` namespace (also env-driven) consumed by the
 * auto-configured JavaMailSender. No credentials live in source.
 */
@ConfigurationProperties(prefix = "haawks")
data class EmailProperties(
    val email: Email = Email(),
    val outbox: Outbox = Outbox(),
    val dev: Dev = Dev()
) {
    data class Email(
        /** Master switch. When false, events accumulate in the outbox and the
         *  dispatcher stays idle — nothing crashes, nothing is delivered. */
        var enabled: Boolean = false,
        /** Envelope From + displayed sender. */
        var from: String = "Haawks Decloud <haawksdecloud@ximanshu.me>",
        /** CTA target for the invitation "sign in" action. */
        var appBaseUrl: String = "http://localhost:5173",
        /** Give up after this many delivery attempts (row becomes FAILED). */
        var maxRetries: Int = 5
    )

    data class Outbox(
        /** How often the dispatcher polls for claimed events. */
        var pollMillis: Long = 10_000,
        /** Events claimed per poll. */
        var batchSize: Int = 10,
        /** P0-1: Kafka delivery for `document.captured` outbox events.
         *  When false, capture events are CLAIMED but deferred back to
         *  PENDING (the "provider disabled; deferred" email convention) —
         *  they accumulate and deliver once enabled. OFF by default: the
         *  producer side must not start pushing events to a broker no one
         *  has configured. */
        var kafkaEnabled: Boolean = false
    )

    /** Dev-only onboarding knobs. All fields default to safe production values. */
    data class Dev(
        /** When true, approveMember generates a temp password and emails it.
         *  NEVER enable in production. */
        var tempPasswordEnabled: Boolean = false
    )
}
 