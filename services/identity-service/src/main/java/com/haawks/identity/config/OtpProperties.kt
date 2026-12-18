package com.haawks.identity.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `identity.otp.*` — email-verification OTP module (Send/Verify/Resend).
 *
 * All values are env-driven via application.yml; no credential lives in
 * source. The OTP code itself is stored in Redis as a SHA-256 hash with a
 * 5-minute TTL; delivery goes through the pluggable [com.haawks.identity.email.OtpEmailSender]
 * (the default is the SMTP sender, disabled-safe like core-app's outbox).
 */
@ConfigurationProperties(prefix = "identity.otp")
data class OtpProperties(
    /** Master switch. When false, send/resend refuse delivery (429-free
     *  "OTP not configured" errors) so the app boots without SMTP. */
    var enabled: Boolean = false,
    /** Legacy full "Name <addr>" sender (used only when [fromAddress] is
     *  empty — the provider's EMAIL_FROM_NAME + EMAIL_FROM block wins). */
    var from: String = "Haawks Decloud <no-reply@haawks.local>",
    /** Displayed sender name (EMAIL_FROM_NAME). */
    var fromName: String = "Haawks Decloud",
    /** Envelope sender address (EMAIL_FROM). */
    var fromAddress: String = "",
    /** OTP validity window. */
    var ttlSec: Long = 300,
    /** Max failed verification attempts before the code is invalidated. */
    var maxAttempts: Int = 5,
    /** Resend cooldown between two OTP issuances for the same email. */
    var resendCooldownSec: Long = 60
)
