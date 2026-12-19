package com.nexora.core.controller

import com.nexora.core.dto.AcceptInvitationRequest
import com.nexora.core.dto.ValidateInvitationRequest
import com.nexora.core.dto.ValidateInvitationResponse
import com.nexora.core.service.InvitationService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * Public invitation acceptance endpoints — no JWT required.
 *
 * Authentication is performed via the invitation token itself (SHA-256 hash
 * lookup in the DB). Tenant isolation is enforced by binding the tenant from
 * the token's DB row after successful lookup — cross-tenant access is
 * impossible because a token maps to exactly one tenant.
 *
 * AuthInterceptor allows these through without JWT (matched by controller
 * class name in its public-class allowlist).
 */
@RestController
@RequestMapping("/api/v1/invitation")
class InvitationController(private val invitationService: InvitationService) {

    @PostMapping("/validate")
    fun validate(@Valid @RequestBody req: ValidateInvitationRequest): ResponseEntity<ValidateInvitationResponse> {
        return try {
            val result = invitationService.validateToken(req.token)
            ResponseEntity.ok(result)
        } catch (ex: Exception) {
            org.slf4j.LoggerFactory.getLogger(InvitationController::class.java)
                .error("Invitation validation failed for token=${req.token.take(8)}...", ex)
            ResponseEntity.ok(
                ValidateInvitationResponse(
                    valid = false,
                    email = null,
                    firmName = null,
                    roleName = null,
                    staffName = null,
                    expiresAt = null,
                    message = "Could not validate invitation. Please try again or contact your Firm Admin."
                )
            )
        }
    }

    @PostMapping("/accept")
    fun accept(@Valid @RequestBody req: AcceptInvitationRequest): ResponseEntity<Map<String, Any>> {
        val result = invitationService.acceptInvitation(
            rawToken = req.token,
            password = req.password,
            firstName = req.firstName,
            lastName = req.lastName
        )
        return if (result.success) {
            ResponseEntity.ok(mapOf(
                "success" to true,
                "message" to result.message,
                "emailVerified" to result.emailVerified
            ))
        } else {
            ResponseEntity.status(HttpStatus.BAD_REQUEST).body(mapOf(
                "success" to false,
                "message" to result.message
            ))
        }
    }
}
