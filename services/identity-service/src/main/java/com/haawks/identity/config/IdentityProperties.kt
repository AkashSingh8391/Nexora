package com.haawks.identity.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "identity")
data class IdentityProperties(
    var issuer: String = "haawks-identity",
    var jwtSecret: String = "change-me-in-production",
    var debug: Boolean = false,
    var accessTokenTtlSec: Long = 3600,
    var refreshTokenTtlSec: Long = 2592000,
    /** Sign-in lockout (A10): max failed password attempts within the window
     *  before the account's sign-in is 429-locked; the counter is Redis-backed
     *  so every replica enforces the same budget. OTP-based logins already
     *  have their own attempt budgets. */
    var loginLockoutMaxAttempts: Int = 5,
    var loginLockoutWindowSec: Long = 900
)
