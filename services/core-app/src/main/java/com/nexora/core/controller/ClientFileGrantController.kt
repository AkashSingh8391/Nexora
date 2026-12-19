package com.nexora.core.controller

import com.nexora.core.api.RequestContexts
import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.GrantPermissionRequest
import com.nexora.core.dto.GrantRequest
import com.nexora.core.service.ClientFileGrantService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.*

@RestController
@RequestMapping("/api/v1/grants")
class ClientFileGrantController(private val grantService: ClientFileGrantService) {

    /** List active grants for a user (Firm Admin view). */
    @GetMapping("/user/{userId}")
    @RequirePermission("user:manage")
    fun listForUser(@PathVariable userId: String): ResponseEntity<List<Map<String, Any?>>> {
        return ResponseEntity.ok(grantService.listGrantsForUser(userId).map { g ->
            mapOf(
                "id" to g.id.toString(),
                "userId" to g.userId.toString(),
                "clientFileId" to g.clientFileId.toString(),
                "permission" to g.permission,
                "grantedAt" to g.grantedAt.toString(),
                "expiresAt" to g.expiresAt?.toString()
            )
        })
    }

    /** Grant a user access to a client file (Firm Admin only). */
    @PostMapping
    @RequirePermission("user:manage")
    fun grant(@Valid @RequestBody req: GrantRequest): ResponseEntity<Map<String, Any?>> {
        val grantedBy = RequestContexts.actingUserId()

        val grant = grantService.grant(req.userId, req.clientFileId, req.permission, req.expiresAt, grantedBy)
        return ResponseEntity.ok(mapOf(
            "id" to grant.id.toString(),
            "userId" to grant.userId.toString(),
            "clientFileId" to grant.clientFileId.toString(),
            "permission" to grant.permission,
            "grantedAt" to grant.grantedAt.toString()
        ))
    }

    /**
     * Idempotent setter for a user's DIRECT client-file permission level
     * (`read` / `write` / `none` = revoke). Backs the Firm Admin
     * Staff-Management screen: the UI's independent Read and Write toggles
     * collapse to one effective level — Write on ⇒ `write`, else Read on
     * ⇒ `read`, else `none`. Existing grants are updated (or revoked) in
     * place; work-group grants are a separate source and are untouched.
     * Gated on `user:manage` like every other mutation on this controller.
     */
    @PutMapping("/user/{userId}/client-file/{clientFileId}/permission")
    @RequirePermission("user:manage")
    fun setPermission(@PathVariable userId: String,
                     @PathVariable clientFileId: String,
                     @Valid @RequestBody req: GrantPermissionRequest): ResponseEntity<Map<String, Any?>> {
        val updatedBy = RequestContexts.actingUserId()
        val result = grantService.updateDirectPermission(userId, clientFileId, req.permission, updatedBy)
        return ResponseEntity.ok(mapOf(
            "userId" to userId,
            "clientFileId" to clientFileId,
            "permission" to (result?.permission ?: "none"),
            "grantId" to result?.id?.toString(),
            "grantedAt" to result?.grantedAt?.toString()
        ))
    }

    /**
     * Revoke a grant. V30: gated on `user:manage` like every other
     * mutation on this controller (list / grant / check / effective) —
     * before this the endpoint was ungated, so ANY authenticated firm
     * member (staff included) could revoke any grant by guessing its UUID.
     */
    @DeleteMapping("/{grantId}")
    @RequirePermission("user:manage")
    fun revoke(@PathVariable grantId: String): ResponseEntity<Void> {
        val revokedBy = RequestContexts.actingUserId()
        grantService.revoke(grantId, revokedBy)
        return ResponseEntity.noContent().build()
    }

    /** Check whether a user has access to a specific client file. */
    @GetMapping("/check")
    @RequirePermission("user:manage")
    fun check(@RequestParam userId: String,
              @RequestParam clientFileId: String,
              @RequestParam(defaultValue = "read") permission: String): ResponseEntity<Map<String, Any?>> {
        val hasAccess = grantService.hasAccess(userId, clientFileId, permission)
        return ResponseEntity.ok(mapOf("hasAccess" to hasAccess))
    }

    /**
     * Merged view of everything a user can see: direct grants + work-group
     * membership grants (§406 Firm Admin view — "what can this user see").
     */
    @GetMapping("/effective")
    @RequirePermission("user:manage")
    fun effective(@RequestParam userId: String): ResponseEntity<List<Map<String, String>>> {
        return ResponseEntity.ok(grantService.listEffectiveGrants(userId))
    }
}
