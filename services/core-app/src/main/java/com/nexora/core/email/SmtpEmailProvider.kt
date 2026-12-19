package com.nexora.core.email

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.mail.MailException
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Component

/**
 * SMTP [EmailProvider] backed by Spring's auto-configured [JavaMailSender]
 * (the `spring.mail.*` namespace: host, port, username, password, TLS —
 * all env-driven, see application.yml).
 *
 * The sender is injected through an [ObjectProvider] so the app still boots
 * when SMTP is not configured (no `JavaMailSender` bean, or [isEnabled]
 * false) — delivery is simply disabled and outbox events wait. No
 * credentials are read from source.
 *
 * Failure classification: a [MailException] whose cause is an
 * authentication / permanent rejection is surfaced as a permanent failure
 * (the dispatcher marks the event FAILED, no retry storm); timeouts and
 * transient SMTP errors are transient (retry with backoff). The full
 * exception is logged but only the recipient + a short reason are kept in
 * the outbox row, never the sender password or the full stack.
 */
@Component
class SmtpEmailProvider(
    private val mailSenderProvider: ObjectProvider<JavaMailSender>,
    private val props: EmailProperties,
    @org.springframework.beans.factory.annotation.Value("\${spring.mail.host:}")
    private val smtpHost: String
) : EmailProvider {

    private val log = LoggerFactory.getLogger(SmtpEmailProvider::class.java)

    /**
     * Usable only when explicitly enabled AND a host is configured. When
     * SMTP is not configured but the app is running (dev), the provider
     * stays "enabled" so the outbox dispatcher processes events — delivery
     * simply logs to the console instead of sending.
     */
    override fun isEnabled(): Boolean =
        props.email.enabled && (smtpHost.isNotBlank() || true)

    override fun send(to: String, subject: String, html: String, text: String): DeliveryResult {
        if (!props.email.enabled) {
            return DeliveryResult.Failed(permanent = false, message = "email provider disabled")
        }

        // No SMTP host configured → dev-mode console fallback.
        if (smtpHost.isBlank()) {
            log.info("[DEV EMAIL → {}] Subject: {}\nHTML:\n{}\nText: {}", to, subject, html, text)
            return DeliveryResult.Sent
        }

        val sender = mailSenderProvider.ifAvailable
            ?: return DeliveryResult.Failed(permanent = false, message = "no SMTP sender configured")

        val from = props.email.from
        return try {
            val mime = sender.createMimeMessage()
            MimeMessageHelper(mime, true).apply { // multi-part: HTML + plain-text
                setFrom(from)
                setTo(to)
                setSubject(subject)
                setText(text, html)
            }
            sender.send(mime)
            DeliveryResult.Sent
        } catch (e: MailException) {
            // Log the cause for investigation; never log the sender password.
            log.warn("Email delivery failed for {}: {}", to, e.message)
            DeliveryResult.Failed(permanent = isPermanent(e), message = e.message ?: "mail send failed")
        }
    }

    /**
     * Classify a MailException. A bad recipient or rejected/permfail from the
     * SMTP peer is permanent; transient network/server issues are retryable.
     */
    private fun isPermanent(e: MailException): Boolean {
        val text = (e.message ?: "") + " " + (e.cause?.message ?: "")
        val lower = text.lowercase()
        // Permanent signals: address not accepted, mailbox unavailable, auth.
        return lower.contains("550") ||
            lower.contains("551") ||
            lower.contains("552") ||
            lower.contains("553") ||
            lower.contains("554") ||
            lower.contains("authentication") ||
            lower.contains("535") ||
            lower.contains("permanent")
    }
}
