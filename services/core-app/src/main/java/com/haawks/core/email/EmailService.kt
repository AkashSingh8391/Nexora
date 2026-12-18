package com.haawks.core.email

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * High-level, reusable email entry points (staff invitation, and — when a
 * provider exists — verification-style messages). The outbox dispatcher is
 * the only production caller today: it renders through this service so the
 * template and transport stay swappable.
 *
 * Failures are returned, not thrown — the caller owns retry/terminal
 * policy. Logs carry recipient + short reason only; no secrets.
 */
@Component
class EmailService(
    private val provider: EmailProvider,
    private val templates: EmailTemplateService,
    private val props: EmailProperties
) {

    private val log = LoggerFactory.getLogger(EmailService::class.java)

    /**
     * Deliver one staff invitation. [deliveryOk] is false when the provider
     * is not usable (dev, no SMTP) — the outbox keeps the event PENDING for
     * later, and the admin can still hand off credentials via the existing
     * first-password flow.
     */
    fun sendInvitation(
        to: String,
        staffName: String?,
        firmName: String,
        roleName: String,
        appBaseUrl: String? = null,
        invitationToken: String? = null
    ): DeliveryResult {
        if (!provider.isEnabled()) {
            log.info("Invitation email to {} not sent: provider disabled", to)
            return DeliveryResult.Failed(permanent = false, message = "email provider disabled")
        }
        val base = appBaseUrl?.takeIf { it.isNotBlank() } ?: props.email.appBaseUrl
        val acceptUrl = invitationToken?.takeIf { it.isNotBlank() }?.let { "$base/accept-invitation?token=$it" }
        val email = templates.invitation(
            staffName = staffName,
            firmName = firmName,
            roleName = roleName,
            invitedEmail = to,
            appBaseUrl = base,
            acceptUrl = acceptUrl
        )
        val result = provider.send(to = to, subject = email.subject, html = email.html, text = email.text)
        when (result) {
            is DeliveryResult.Sent -> log.info("Invitation email sent to {}", to)
            is DeliveryResult.Failed -> log.warn("Invitation email to {} failed: {}", to, result.message)
        }
        return result
    }

    /**
     * Dev-only: deliver a temporary password to a newly approved member.
     * The plaintext password is never persisted — only its BCrypt hash is
     * stored in the users row, and the member must change it on first login.
     */
    fun sendTemporaryPassword(
        to: String,
        staffName: String?,
        firmName: String,
        roleName: String,
        temporaryPassword: String,
        appBaseUrl: String? = null
    ): DeliveryResult {
        if (!provider.isEnabled()) {
            log.info("Temporary password email to {} not sent: provider disabled", to)
            return DeliveryResult.Failed(permanent = false, message = "email provider disabled")
        }
        val base = appBaseUrl?.takeIf { it.isNotBlank() } ?: props.email.appBaseUrl
        val email = templates.temporaryPassword(
            staffName = staffName,
            firmName = firmName,
            roleName = roleName,
            invitedEmail = to,
            temporaryPassword = temporaryPassword,
            appBaseUrl = base
        )
        val result = provider.send(to = to, subject = email.subject, html = email.html, text = email.text)
        when (result) {
            is DeliveryResult.Sent -> log.info("Temporary password email sent to {}", to)
            is DeliveryResult.Failed -> log.warn("Temporary password email to {} failed: {}", to, result.message)
        }
        return result
    }
}
