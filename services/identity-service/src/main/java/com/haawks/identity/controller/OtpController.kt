package com.haawks.identity.controller

import com.haawks.identity.service.AuthService
import com.haawks.identity.service.EmailOtpService
import com.haawks.identity.service.RateLimitedException
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Email-verification OTP module: Send / Verify / Resend.
 *
 * Distinct from the phone-OTP and login-code flows — this verifies the
 * user's EMAIL (PostgreSQL email_verified + PENDING → ACTIVE) over a
 * 6-digit code delivered by SMTP. The Firm Admin member-approval gate
 * (PENDING_APPROVAL) is untouched: those users can receive/verify the code
 * but the activation flip is refused until their Firm Admin approves.
 *
 * All three routes are public (no Bearer yet — the user being verified has
 * no valid session), so they are also opened in IdentityConfig's filter
 * chain.
 */
@RestController
@RequestMapping("/api/v1/auth/otp")
class OtpController(
    private val emailOtpService: EmailOtpService,
    private val authService: AuthService
) {

    /** Send a fresh 6-digit code to [email] (first issuance). */
    @PostMapping("/send")
    fun send(@Valid @RequestBody request: OtpSendRequest): ResponseEntity<OtpSendResponse> {
        return try {
            val issued = emailOtpService.send(request.email)
            ok(issued, request.email)
        } catch (e: RateLimitedException) {
            rateLimited(e, request.email)
        }
    }

    /** Resend after the 60 s cooldown (a new code replaces the previous one). */
    @PostMapping("/resend")
    fun resend(@Valid @RequestBody request: OtpSendRequest): ResponseEntity<OtpSendResponse> {
        return try {
            val issued = emailOtpService.send(request.email)
            ok(issued, request.email)
        } catch (e: RateLimitedException) {
            rateLimited(e, request.email)
        }
    }

    /** Verify [code]; on success the caller's PostgreSQL email status flips. */
    @PostMapping("/verify")
    fun verify(@Valid @RequestBody request: OtpVerifyRequest): ResponseEntity<OtpVerifyResponse> {
        return try {
            emailOtpService.verify(request.email, request.code)
            // PostgreSQL update: email_verified = TRUE (+ PENDING → ACTIVE;
            // PENDING_APPROVAL users stay held behind the approval gate).
            val user = authService.markEmailVerified(request.email)
            ResponseEntity.ok(OtpVerifyResponse(verified = true, status = user.status))
        } catch (e: IllegalArgumentException) {
            // Wrong code (budget decremented by the service) — 400, not 429.
            ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(OtpVerifyResponse(verified = false, error = e.message ?: "Invalid or expired code"))
        } catch (e: RateLimitedException) {
            // No pending code, or attempt budget exhausted.
            ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(OtpVerifyResponse(verified = false, error = e.message ?: "Too many attempts"))
        }
    }

    // ── Response builders ──────────────────────────────────────────────────
    private fun ok(issued: EmailOtpService.OtpIssued, email: String): ResponseEntity<OtpSendResponse> {
        // The code reached the user's email; nothing is echoed back.
        return ResponseEntity.ok(
            OtpSendResponse(masked = issued.masked, expiresIn = issued.expiresInSeconds)
        )
    }

    private fun rateLimited(e: RateLimitedException, email: String): ResponseEntity<OtpSendResponse> {
        val masked = "${email.take(1)}***@${email.substringAfter('@', "")}"
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .body(OtpSendResponse(expiresIn = 0, masked = masked, error = e.message))
    }
}

// ── DTOs ───────────────────────────────────────────────────────────────────
data class OtpSendRequest(
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    val email: String
)

data class OtpSendResponse(
    val masked: String,
    val expiresIn: Long,
    val error: String? = null
)

data class OtpVerifyRequest(
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    val email: String,
    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String
)

data class OtpVerifyResponse(
    val verified: Boolean,
    /** The user's status after the PostgreSQL update (ACTIVE, or still
     *  PENDING_APPROVAL when the Firm Admin approval gate holds activation). */
    val status: String? = null,
    val error: String? = null
)
