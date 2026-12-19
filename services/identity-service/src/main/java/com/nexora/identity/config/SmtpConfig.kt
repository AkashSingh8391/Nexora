package com.nexora.identity.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.JavaMailSenderImpl
import java.util.Properties

/**
 * Builds the [JavaMailSender] used by the email-OTP module, honouring the
 * provider's `EMAIL_SECURE` flag end-to-end:
 *
 *   EMAIL_SECURE=true  → implicit TLS (SMTPS): protocol `smtps`, properties
 *                        under `mail.smtps.*`, STARTTLS disabled (the
 *                        connection is already encrypted). The port-465
 *                        case in the credential block.
 *   EMAIL_SECURE=false → opportunistic STARTTLS over port 587: protocol
 *                        `smtp`, `mail.smtp.starttls.enable=true`.
 *
 * This bean is `@Primary` and shadows spring-boot-starter-mail's
 * auto-configured sender (the auto-configuration backs off when a
 * user-defined JavaMailSender bean is present). When the host is empty
 * (unconfigured local dev) the sender is still created but
 * [com.nexora.identity.email.SmtpOtpEmailSender.isEnabled] stays false
 * (it also checks the host), so /auth/otp/* fail clean — the app boots
 * with no SMTP at all.
 *
 * All values come from the environment (EMAIL_*/SMTP_* in application.yml);
 * no credential is ever written to source.
 */
@Configuration
class SmtpConfig {

    @Bean
    @Primary
    fun otpJavaMailSender(
        @Value("\${EMAIL_HOST:\${SMTP_HOST:}}") host: String,
        @Value("\${EMAIL_PORT:465}") port: Int,
        @Value("\${EMAIL_SECURE:true}") secure: Boolean,
        @Value("\${EMAIL_USER:\${SMTP_USERNAME:}}") username: String,
        @Value("\${EMAIL_PASSWORD:\${SMTP_PASSWORD:}}") password: String
    ): JavaMailSender {
        val proto = if (secure) "mail.smtps" else "mail.smtp"
        val props = Properties().apply {
            setProperty("$proto.auth", "true")
            // Implicit TLS (smtps) must NOT re-issue STARTTLS; STARTTLS only
            // applies to the plain `smtp` transport.
            setProperty("$proto.starttls.enable", if (secure) "false" else "true")
            setProperty("$proto.connectiontimeout", "5000")
            setProperty("$proto.timeout", "5000")
            setProperty("$proto.writetimeout", "5000")
        }
        return JavaMailSenderImpl().apply {
            this.host = host
            this.port = port
            this.username = username
            this.password = password
            this.protocol = if (secure) "smtps" else "smtp"
            setJavaMailProperties(props)
        }
    }
}
