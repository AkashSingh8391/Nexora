package com.haawks.identity.controller

import com.haawks.identity.config.IdentityProperties
import com.haawks.identity.service.AuthResponse
import com.haawks.identity.service.AuthService
import com.haawks.identity.service.LoginRequest
import com.haawks.identity.service.OtpService
import com.haawks.identity.service.RateLimitedException
import com.haawks.identity.service.RefreshRequest
import com.haawks.identity.service.RegisterRequest
import com.haawks.identity.service.TokenPair
import com.haawks.identity.service.TokenService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.*

@RestController
@RequestMapping("/api/v1/auth")
class AuthController(
    private val authService: AuthService,
    private val otpService: OtpService,
    private val props: IdentityProperties
) {
    @PostMapping("/send-otp")
    fun sendOtp(@Valid @RequestBody request: SendOtpRequest): ResponseEntity<SendOtpResponse> {
        return try {
            otpService.generate(request.phone)
            ResponseEntity.ok(SendOtpResponse(expiresIn = 300, masked = maskPhone(request.phone)))
        } catch (e: RateLimitedException) {
            ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(
                SendOtpResponse(expiresIn = 0, masked = maskPhone(request.phone), error = e.message)
            )
        }
    }

    @PostMapping("/register")
    fun register(@Valid @RequestBody request: RegisterRequest): ResponseEntity<AuthResponse> {
        val result = authService.register(request)
        return ResponseEntity.status(HttpStatus.CREATED).body(result)
    }

    @PostMapping("/login")
    fun login(@Valid @RequestBody request: LoginRequest): ResponseEntity<TokenPair> {
        return ResponseEntity.ok(authService.login(request))
    }

    @PostMapping("/verify")
    fun verify(@Valid @RequestBody request: VerifyOtpRequest): ResponseEntity<VerifyOtpResponse> {
        val ok = otpService.verify(request.phone, request.code)
        return if (ok) {
            ResponseEntity.ok(VerifyOtpResponse(accessToken = "otp-verified-${request.phone.takeLast(4)}", refreshToken = null, expiresIn = 86400))
        } else {
            ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(VerifyOtpResponse(accessToken = null, refreshToken = null, expiresIn = 0, error = "Invalid or expired code"))
        }
    }

    @PostMapping("/refresh")
    fun refresh(@Valid @RequestBody request: RefreshRequest): ResponseEntity<TokenPair> {
        return ResponseEntity.ok(authService.refresh(request))
    }

    // ── Email-code sign-in: "Enter Email" step → "Verify Code" step. ──────
    /** Step 1: send a login code to the email (6-digit, 5-min TTL, 30s cooldown). */
    @PostMapping("/login-code")
    fun sendLoginCode(@Valid @RequestBody request: SendLoginCodeRequest): ResponseEntity<SendLoginCodeResponse> {
        return try {
            val code = authService.sendLoginCode(request.email)
            val masked = "${request.email.lowercase().take(1)}***@${request.email.substringAfter('@', "")}"
            // In dev/debug mode, echo the code so the frontend can display it.
            val debugCode = if (props.debug) code else null
            ResponseEntity.ok(SendLoginCodeResponse(expiresIn = 300, masked = masked, debugCode = debugCode))
        } catch (e: RateLimitedException) {
            ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(
                SendLoginCodeResponse(expiresIn = 0, masked = request.email, error = e.message)
            )
        }
    }

    /** Step 2: verify the code and issue the token pair (same result as /login). */
    @PostMapping("/verify-code")
    fun verifyCode(@Valid @RequestBody request: VerifyCodeRequest): ResponseEntity<TokenPair> {
        return ResponseEntity.ok(authService.verifyLoginCode(request.email, request.code))
    }

    @PostMapping("/logout")
    fun logout(@RequestAttribute("X-User-ID") userId: String,
               @RequestParam refreshToken: String? = null): ResponseEntity<Void> {
        refreshToken?.let { authService.logout(UUID.fromString(userId), it) }
        return ResponseEntity.noContent().build()
    }

    // ── Account activation + session/password management (Bearer-authed;
    //    X-User-ID is resolved by JwtAuthFilter from the verified token). ──

    /** Issue an email activation code for a PENDING account. */
    @PostMapping("/email-code")
    fun sendEmailCode(@RequestAttribute("X-User-ID") userId: String): ResponseEntity<EmailCodeResponse> {
        // The activation code is delivered to the user's email (SMTP); no
        // on-screen or debug fallback.
        val activation = authService.sendEmailActivation(UUID.fromString(userId))
        val masked = "${activation.userEmail.take(1)}***@${activation.userEmail.substringAfter('@')}"
        return ResponseEntity.ok(EmailCodeResponse(masked = masked))
    }

    /** Public: send email verification code for onboarding (no auth required). */
    @PostMapping("/onboarding/send-verification")
    fun sendOnboardingVerification(@Valid @RequestBody req: SendOnboardingVerificationRequest): ResponseEntity<Map<String, String>> {
        val result = authService.sendOnboardingVerification(req.email)
        return ResponseEntity.ok(mapOf(
            "masked" to result.masked
        ))
    }

    /** Public: verify email code for onboarding (no auth required). */
    @PostMapping("/onboarding/verify-email")
    fun verifyOnboardingEmail(@Valid @RequestBody req: VerifyOnboardingEmailRequest): ResponseEntity<Map<String, String>> {
        val user = authService.verifyOnboardingEmail(req.email, req.code)
        return ResponseEntity.ok(mapOf(
            "status" to user.status,
            "emailVerified" to user.emailVerified.toString()
        ))
    }

    /** Verify the activation code → PENDING becomes ACTIVE. */
    @PostMapping("/verify-email")
    fun verifyEmail(@RequestAttribute("X-User-ID") userId: String,
                    @Valid @RequestBody request: VerifyEmailRequest): ResponseEntity<Map<String, String>> {
        val user = authService.verifyEmail(UUID.fromString(userId), request.code)
        return ResponseEntity.ok(
            mapOf(
                "status" to user.status,
                "emailVerified" to user.emailVerified.toString()
            )
        )
    }

    /** Self-service password change (proves current password, revokes other sessions). */
    @PostMapping("/change-password")
    fun changePassword(@RequestAttribute("X-User-ID") userId: String,
                       @Valid @RequestBody request: ChangePasswordRequest): ResponseEntity<Void> {
        authService.changePassword(UUID.fromString(userId), request.currentPassword, request.newPassword)
        return ResponseEntity.noContent().build()
    }

    /**
     * Dev-only: complete the temp-password onboarding by setting a permanent password.
     * The caller must present the temp-password challenge JWT in the Authorization header.
     * No current password is required because the user already proved possession of the temp
     * password during /login.
     */
    @PostMapping("/force-password-change")
    fun forcePasswordChange(@RequestAttribute("X-User-ID") userId: String,
                            @Valid @RequestBody request: ForcePasswordChangeRequest): ResponseEntity<Void> {
        authService.forcePasswordChange(UUID.fromString(userId), request.newPassword)
        return ResponseEntity.noContent().build()
    }

    /** "Sign out everywhere": revoke all refresh sessions for this user. */
    @PostMapping("/revoke-sessions")
    fun revokeSessions(@RequestAttribute("X-User-ID") userId: String): ResponseEntity<Map<String, Int>> {
        val revoked = authService.revokeAllSessions(UUID.fromString(userId))
        return ResponseEntity.ok(mapOf("revoked_sessions" to revoked))
    }

    // ── MFA (Gap 2: "Require MFA for Firm Admins") ──────────────────────────

    /** Enable MFA for the calling user (BFF: JWT-authenticated; MFA is a self-service action). */
    @PostMapping("/mfa/enable")
    fun enableMfa(@RequestAttribute("X-User-ID") userId: String): ResponseEntity<Map<String, String>> {
        return ResponseEntity.ok(authService.enableMfa(UUID.fromString(userId)))
    }

    /** Disable MFA (requires re-authentication at the controller layer in production). */
    @PostMapping("/mfa/disable")
    fun disableMfa(@RequestAttribute("X-User-ID") userId: String): ResponseEntity<Void> {
        authService.disableMfa(UUID.fromString(userId))
        return ResponseEntity.noContent().build()
    }

    /**
     * Second-factor step for FIRM_ADMIN users who received an MFA challenge during /login.
     * Body: { "email": "...", "code": "123456", "mfaToken": "<challenge JWT>" }
     */
    @PostMapping("/mfa/verify")
    fun verifyMfa(@Valid @RequestBody request: VerifyMfaRequest): ResponseEntity<TokenPair> {
        return ResponseEntity.ok(authService.verifyMfa(request.email, request.code, request.mfaToken))
    }
}

// ── MFA request DTOs ─────────────────────────────────────────────────────────
data class VerifyMfaRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    val email: String,

    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String,

    @field:jakarta.validation.constraints.NotBlank(message = "MFA challenge token is required")
    val mfaToken: String
)

data class VerifyEmailRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String
)

data class ChangePasswordRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Current password is required")
    val currentPassword: String,
    @field:jakarta.validation.constraints.NotBlank(message = "New password is required")
    @field:jakarta.validation.constraints.Size(min = 10, max = 128, message = "New password must be 10-128 characters")
    val newPassword: String
)

data class ForcePasswordChangeRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "New password is required")
    @field:jakarta.validation.constraints.Size(min = 10, max = 128, message = "New password must be 10-128 characters")
    val newPassword: String
)

data class EmailCodeResponse(
    val masked: String,
    val error: String? = null
)

data class SendOtpRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Phone is required")
    val phone: String
)

data class SendOtpResponse(
    val expiresIn: Int,
    val masked: String,
    val error: String? = null
)

data class SendLoginCodeRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    val email: String
)

data class SendLoginCodeResponse(
    val expiresIn: Int,
    val masked: String,
    /** Dev-only: the OTP code echoed for on-screen copy (present when identity.debug=true). */
    val debugCode: String? = null,
    val error: String? = null
)

data class VerifyCodeRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    val email: String,
    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String
)

data class VerifyOtpRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Phone is required")
    val phone: String,
    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String
)

data class VerifyOtpResponse(
    val accessToken: String?,
    val refreshToken: String?,
    val expiresIn: Long,
    val error: String? = null
)

data class SendOnboardingVerificationRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    val email: String
)

data class VerifyOnboardingEmailRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    val email: String,
    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String
)

fun maskPhone(phone: String): String {
    val cleaned = phone.filter { it.isDigit() || it == '+' }
    return if (cleaned.length <= 4) "****" else "****${cleaned.takeLast(4)}"
}
