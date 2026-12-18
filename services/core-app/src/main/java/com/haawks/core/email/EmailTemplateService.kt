package com.haawks.core.email

/**
 * Renders transactional email content. Pure functions of the inputs — no
 * I/O, so it is trivially testable. Kept separate from the provider so the
 * HTML can evolve without touching dispatch logic.
 */
@org.springframework.stereotype.Component
class EmailTemplateService {

    data class InvitationEmail(
        val subject: String,
        val html: String,
        val text: String
    )

    /**
     * Staff invitation. The CTA is the app's existing email-code sign-in
     * (`/login` → "Enter Email → Verify Code"), which is the ONLY
     * activation path in the system (identity-service `/auth/email-code`
     * + `/auth/verify-email`, PENDING → ACTIVE). No token is embedded in
     * the URL — a second, URL-carried verification mechanism would
     * duplicate that flow and break tenant isolation.
     */
    fun invitation(
        staffName: String?,
        firmName: String,
        roleName: String,
        invitedEmail: String,
        appBaseUrl: String,
        acceptUrl: String? = null,
        /** Optional firm business type shown as an extra invitation detail line. */
        businessType: String? = null
    ): InvitationEmail {
        val hello = staffName?.takeIf { it.isNotBlank() } ?: "there"
        // When an invitation token exists, the CTA goes to /accept-invitation
        // where the member sets their password and verifies their email.
        // Otherwise fall back to the email-code sign-in at /login.
        val ctaUrl = acceptUrl?.takeIf { it.isNotBlank() } ?: "$appBaseUrl/login"
        val ctaText = if (acceptUrl != null) "Accept invitation & set password" else "Sign in to Haawks Decloud"

        val subject = "You're invited to join $firmName on Haawks Decloud"

        // Build an extra details line when a business type was provided.
        val businessLine = if (!businessType.isNullOrBlank()) {
            "<p style=\"font-size:14px;line-height:21px;margin:0 0 8px;color:#5a6170;\">" +
            "<strong>Business type</strong>: $businessType</p>"
        } else ""

        val html = """
            <!doctype html>
            <html lang="en">
            <body style="margin:0;background:#f5f6f8;font-family:Arial,Helvetica,sans-serif;color:#1e2532;">
              <table role="presentation" width="100%" cellpadding="0" cellspacing="0">
                <tr>
                  <td align="center" style="padding:32px 16px;">
                    <table role="presentation" width="100%" style="max-width:560px;background:#ffffff;border-radius:8px;overflow:hidden;">
                      <tr>
                        <td style="padding:28px 32px;background:#241f3a;">
                          <div style="color:#ffffff;font-size:18px;font-weight:bold;">Haawks Decloud</div>
                          <div style="color:#c9c4e4;font-size:13px;">Firm workspace</div>
                        </td>
                      </tr>
                      <tr>
                        <td style="padding:28px 32px;">
                          <p style="font-size:15px;line-height:22px;margin:0 0 16px;">
                            Hello $hello,
                          </p>
                          <p style="font-size:15px;line-height:22px;margin:0 0 16px;">
                            You have been invited to join <strong>$firmName</strong> as a <strong>$roleName</strong> member.
                          </p>
                          $businessLine
                          <p style="font-size:14px;line-height:21px;margin:0 0 8px;color:#5a6170;">
                            Click the button below to accept your invitation, set your password, and verify your email.
                          </p>
                          <table role="presentation" style="margin:20px 0;">
                            <tr><td align="center">
                              <a href="$ctaUrl"
                                 style="display:inline-block;background:#6d28d9;color:#ffffff;font-size:14px;font-weight:bold;
                                        text-decoration:none;padding:12px 22px;border-radius:6px;">
                                $ctaText
                              </a>
                            </td></tr>
                          </table>
                          <p style="font-size:13px;line-height:20px;margin:0 0 16px;color:#5a6170;">
                            <strong>Invitation details</strong><br/>
                            Firm: $firmName<br/>
                            Role: $roleName<br/>
                            Invited email: $invitedEmail
                          </p>
                          <p style="font-size:12px;line-height:18px;margin:0 0 16px;color:#8b91a0;">
                            This invitation link is unique to you and will expire in 7 days. If the button doesn't work, copy and paste this link into your browser:<br/>
                            <span style="word-break:break-all;">$ctaUrl</span>
                          </p>
                          <p style="font-size:12px;line-height:18px;margin:0;color:#8b91a0;">
                            If you didn't request this invitation, you can safely ignore this email.
                          </p>
                        </td>
                      </tr>
                    </table>
                    <p style="max-width:560px;margin:16px auto 0;font-size:11px;color:#9aa0ad;">
                      Haawks Decloud — one client file, every document, clear evidence.
                    </p>
                  </td>
                </tr>
              </table>
            </body>
            </html>
        """.trimIndent()

        val businessText = if (!businessType.isNullOrBlank()) {
            "\n  | Business type: $businessType\n"
        } else ""

        val text = """
            |You're invited to join $firmName on Haawks Decloud
            |
            |Hello $hello,
            |
            |You have been invited to join $firmName as a $roleName member.$businessText
            |
            |Accept your invitation and set your password:
            |
            |  $ctaUrl
            |
            |Invitation details:
            |  Firm: $firmName
            |  Role: $roleName
            |  Invited email: $invitedEmail
            |
            |This invitation link is unique to you and will expire in 7 days.
            |If you didn't request this invitation, you can safely ignore this email.
        """.trimMargin()

        return InvitationEmail(subject = subject, html = html, text = text)
    }

    /**
     * Dev-only temporary password onboarding email. Contains the member's
     * temporary password so they can log in immediately; they will be
     * forced to change it on first login.
     */
    fun temporaryPassword(
        staffName: String?,
        firmName: String,
        roleName: String,
        invitedEmail: String,
        temporaryPassword: String,
        appBaseUrl: String
    ): InvitationEmail {
        val hello = staffName?.takeIf { it.isNotBlank() } ?: "there"
        val loginUrl = "$appBaseUrl/login"
        val subject = "Welcome to Haawks Decloud – Activate Your Account"

        val html = """
            <!doctype html>
            <html lang="en">
            <body style="margin:0;background:#f5f6f8;font-family:Arial,Helvetica,sans-serif;color:#1e2532;">
              <table role="presentation" width="100%" cellpadding="0" cellspacing="0">
                <tr>
                  <td align="center" style="padding:32px 16px;">
                    <table role="presentation" width="100%" style="max-width:560px;background:#ffffff;border-radius:8px;overflow:hidden;">
                      <tr>
                        <td style="padding:28px 32px;background:#241f3a;">
                          <div style="color:#ffffff;font-size:18px;font-weight:bold;">Haawks Decloud</div>
                          <div style="color:#c9c4e4;font-size:13px;">Firm workspace</div>
                        </td>
                      </tr>
                      <tr>
                        <td style="padding:28px 32px;">
                          <p style="font-size:15px;line-height:22px;margin:0 0 16px;">
                            Hello $hello,
                          </p>
                          <p style="font-size:15px;line-height:22px;margin:0 0 16px;">
                            You have been invited to join <strong>$firmName</strong> as a <strong>$roleName</strong> member.
                          </p>
                          <p style="font-size:14px;line-height:21px;margin:0 0 8px;color:#5a6170;">
                            Use the temporary password below to sign in. You will be asked to change it after your first login.
                          </p>
                          <table role="presentation" style="margin:20px 0;">
                            <tr><td align="center" style="padding:14px 18px;background:#f3f0ff;border-radius:6px;border:1px dashed #6d28d9;">
                              <span style="font-size:13px;color:#5a6170;">Temporary password</span><br/>
                              <span style="font-size:20px;font-weight:bold;letter-spacing:2px;color:#1e2532;">$temporaryPassword</span>
                            </td></tr>
                          </table>
                          <table role="presentation" style="margin:20px 0;">
                            <tr><td align="center">
                              <a href="$loginUrl"
                                 style="display:inline-block;background:#6d28d9;color:#ffffff;font-size:14px;font-weight:bold;
                                        text-decoration:none;padding:12px 22px;border-radius:6px;">
                                Sign in to Haawks Decloud
                              </a>
                            </td></tr>
                          </table>
                          <p style="font-size:13px;line-height:20px;margin:0 0 16px;color:#5a6170;">
                            <strong>Account details</strong><br/>
                            Email: $invitedEmail<br/>
                            Firm: $firmName<br/>
                            Role: $roleName<br/>
                            Login URL: $loginUrl
                          </p>
                          <p style="font-size:13px;line-height:20px;margin:0 0 16px;color:#5a6170;">
                            <strong>Next steps</strong><br/>
                            1. Sign in with the temporary password above.<br/>
                            2. Complete the email verification code sent to your inbox.<br/>
                            3. Choose a new permanent password.
                          </p>
                          <p style="font-size:12px;line-height:18px;margin:0 0 16px;color:#8b91a0;">
                            If you didn't request this invitation, you can safely ignore this email.
                          </p>
                        </td>
                      </tr>
                    </table>
                    <p style="max-width:560px;margin:16px auto 0;font-size:11px;color:#9aa0ad;">
                      Haawks Decloud — one client file, every document, clear evidence.
                    </p>
                  </td>
                </tr>
              </table>
            </body>
            </html>
        """.trimIndent()

        val text = """
            |Your Haawks Decloud temporary password
            |
            |Hello $hello,
            |
            |You have been invited to join $firmName as a $roleName member.
            |
            |Temporary password: $temporaryPassword
            |Login URL: $loginUrl
            |
            |Account details:
            |  Email: $invitedEmail
            |  Firm: $firmName
            |  Role: $roleName
            |
            |Next steps:
            |  1. Sign in with the temporary password above.
            |  2. Complete the email verification code sent to your inbox.
            |  3. Choose a new permanent password.
            |
            |If you didn't request this invitation, you can safely ignore this email.
        """.trimMargin()

        return InvitationEmail(subject = subject, html = html, text = text)
    }
}
