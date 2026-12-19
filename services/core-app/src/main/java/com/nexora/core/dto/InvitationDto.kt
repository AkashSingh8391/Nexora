package com.nexora.core.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

// ── Invitation Tokens ───────────────────────────────────────────────────────
data class ValidateInvitationRequest(
    @field:NotBlank val token: String
)

data class ValidateInvitationResponse(
    val valid: Boolean,
    val email: String?,
    val firmName: String?,
    val roleName: String?,
    val staffName: String?,
    val expiresAt: String?,
    val message: String?
)

data class AcceptInvitationRequest(
    @field:NotBlank val token: String,
    @field:NotBlank
    @field:Size(min = 10, max = 128, message = "Password must be 10-128 characters")
    val password: String,
    val firstName: String? = null,
    val lastName: String? = null
)

data class AcceptInvitationResponse(
    val success: Boolean,
    val message: String,
    val email: String? = null,
    val emailVerified: Boolean = false
)

data class ResendInvitationOtpRequest(
    @field:NotBlank val token: String
)

data class ResendInvitationOtpResponse(
    val sent: Boolean,
    val masked: String?,
    val expiresIn: Int?,
    val message: String?
)
