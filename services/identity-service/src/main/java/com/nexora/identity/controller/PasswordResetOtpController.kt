package com.nexora.identity.controller

import com.nexora.identity.service.PasswordResetOtpService
import com.nexora.identity.service.RateLimitedException
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Forgot-password routes (PRD §5.5): request + verify a 6-digit email OTP
 * that authorises a password reset without a current-password proof.
 *
 * All three routes are public (the user has no session — that's why they're
 * resetting), so they are opened in [com.nexora.identity.config.IdentityConfig]
 * alongside the other /api/v1/auth allowlist entries. The account gate
 * (no account → 400, suspended → 409) happens at /verify inside
 * [PasswordResetOtpService.verify], after the code check.
 *
 * The verify route takes the new password in the same request as the code:
 * a verified code is single-use and its TTL is 5 min, so a two-step
 * "verify → hold a ticket → set password" design would only add a
 * Redis-backed ticket with no real security gain.
 */
@RestController
@RequestMapping("/api/v1/auth/password-reset")
class PasswordResetOtpController(
    private val passwordResetOtpService: PasswordResetOtpService
) {

    /** Send a fresh 6-digit reset code to [email] (first issuance). */
    @PostMapping("/send")
    fun send(@Valid @RequestBody request: ResetSendRequest): ResponseEntity<ResetSendResponse> {
        return try {
            val issued = passwordResetOtpService.send(request.email)
            ok(issued)
        } catch (e: RateLimitedException) {
            rateLimited(e, request.email)
        } catch (e: IllegalArgumentException) {
            notConfigured(e, request.email)
        }
    }

    /** Resend after the 60 s cooldown (a new code replaces the previous one). */
    @PostMapping("/resend")
    fun resend(@Valid @RequestBody request: ResetSendRequest): ResponseEntity<ResetSendResponse> {
        return try {
            val issued = passwordResetOtpService.send(request.email)
            ok(issued)
        } catch (e: RateLimitedException) {
            rateLimited(e, request.email)
        } catch (e: IllegalArgumentException) {
            notConfigured(e, request.email)
        }
    }

    /** Verify [code] + set [newPassword]; on success all refresh sessions revoke. */
    @PostMapping("/verify")
    fun verify(@Valid @RequestBody request: ResetVerifyRequest): ResponseEntity<ResetVerifyResponse> {
        return try {
            passwordResetOtpService.verify(request.email, request.code, request.newPassword)
            ResponseEntity.ok(ResetVerifyResponse(reset = true))
        } catch (e: RateLimitedException) {
            ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(ResetVerifyResponse(reset = false, error = e.message ?: "Too many attempts"))
        } catch (e: IllegalArgumentException) {
            ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ResetVerifyResponse(reset = false, error = e.message ?: "Invalid or expired code"))
        } catch (e: IllegalStateException) {
            ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ResetVerifyResponse(reset = false, error = e.message ?: "Account conflict"))
        }
    }

    // ── Response builders (mirror OtpController's conventions) ────────────
    private fun ok(issued: PasswordResetOtpService.OtpIssued): ResponseEntity<ResetSendResponse> {
        return ResponseEntity.ok(
            ResetSendResponse(masked = issued.masked, expiresIn = issued.expiresInSeconds)
        )
    }

    private fun rateLimited(e: RateLimitedException, email: String): ResponseEntity<ResetSendResponse> {
        val masked = "${email.take(1)}***@${email.substringAfter('@', "")}"
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .body(ResetSendResponse(expiresIn = 0, masked = masked, error = e.message))
    }

    private fun notConfigured(e: IllegalArgumentException, email: String): ResponseEntity<ResetSendResponse> {
        val masked = "${email.take(1)}***@${email.substringAfter('@', "")}"
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ResetSendResponse(expiresIn = 0, masked = masked, error = e.message))
    }
}

// ── DTOs ───────────────────────────────────────────────────────────────────
data class ResetSendRequest(
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    val email: String
)

data class ResetSendResponse(
    val masked: String,
    val expiresIn: Long,
    val error: String? = null
)

data class ResetVerifyRequest(
    @field:jakarta.validation.constraints.Email(message = "Must be a valid email")
    @field:jakarta.validation.constraints.NotBlank(message = "Email is required")
    val email: String,
    @field:jakarta.validation.constraints.NotBlank(message = "Code is required")
    @field:jakarta.validation.constraints.Size(min = 6, max = 6, message = "Code must be 6 digits")
    val code: String,
    @field:jakarta.validation.constraints.NotBlank(message = "New password is required")
    @field:jakarta.validation.constraints.Size(min = 10, max = 128, message = "New password must be 10-128 characters")
    val newPassword: String
)

data class ResetVerifyResponse(
    val reset: Boolean,
    val error: String? = null
)
