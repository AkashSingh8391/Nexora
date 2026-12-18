package com.haawks.identity.email

import com.haawks.identity.config.OtpProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.mail.MailException
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Component

@Component
class SmtpOtpEmailSender(
    private val mailSenderProvider: ObjectProvider<JavaMailSender>,
    private val props: OtpProperties,
    @org.springframework.beans.factory.annotation.Value("${'$'}{spring.mail.host:}")
    private val smtpHost: String
) : OtpEmailSender {

    private val log = LoggerFactory.getLogger(SmtpOtpEmailSender::class.java)

    override fun isEnabled(): Boolean = true

    override fun send(to: String, subject: String, body: String): DeliveryResult {
        if (smtpHost.isBlank()) {
            log.info("[DEV EMAIL → {}] Subject: {}\nBody:\n{}", to, subject, body)
            return DeliveryResult.Sent
        }

        val sender = mailSenderProvider.ifAvailable
            ?: return DeliveryResult.Failed(permanent = false, message = "no SMTP sender configured")
        val from = props.fromAddress
            .takeIf { it.isNotBlank() }
            ?.let { "${props.fromName.trim()} <$it>" }
            ?: props.from
        return try {
            val mime = sender.createMimeMessage()
            MimeMessageHelper(mime).apply {
                setFrom(from)
                setTo(to)
                setSubject(subject)
                setText(body)
            }
            sender.send(mime)
            DeliveryResult.Sent
        } catch (e: MailException) {
            log.warn("OTP email to {} failed: {}", to, e.message)
            DeliveryResult.Failed(permanent = isPermanent(e), message = e.message ?: "mail send failed")
        }
    }

    private fun isPermanent(e: MailException): Boolean {
        val text = ((e.message ?: "") + " " + (e.cause?.message ?: "")).lowercase()
        return text.contains("550") || text.contains("551") || text.contains("552") ||
            text.contains("553") || text.contains("554") || text.contains("authentication") ||
            text.contains("535")
    }
}
