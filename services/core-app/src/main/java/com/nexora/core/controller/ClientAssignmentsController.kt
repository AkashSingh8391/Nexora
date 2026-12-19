package com.nexora.core.controller

import com.nexora.core.api.RequestContexts
import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.AssignClientRequest
import com.nexora.core.dto.AssignedClientResponse
import com.nexora.core.dto.ClientAssignmentResponse
import com.nexora.core.service.ClientAssignmentService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * Phase 6: staff / partner assignment on clients.
 *
 * "Assignment" = write grant on the client's DEDICATED client file (the
 * existing object-level access model, §405/§406). Firm Admin only — the
 * same `user:manage` permission that already gates client-file grants.
 *
 * `GET /clients/my-clients` is deliberately NOT permission-gated beyond
 * firm auth: it returns only the callers OWN assignments (direct grants +
 * work-group memberships), so a STAFF account without `clients:read` can
 * still list the clients assigned to them.
 */
@RestController
@RequestMapping("/api/v1/clients")
class ClientAssignmentsController(private val service: ClientAssignmentService) {

    @PostMapping("/{clientId}/assignments")
    @RequirePermission("user:manage")
    fun assign(
        @PathVariable clientId: String,
        @Valid @RequestBody request: AssignClientRequest
    ): ResponseEntity<ClientAssignmentResponse> {
        val result = service.assign(clientId, request, RequestContexts.actingUserId())
        return ResponseEntity.status(HttpStatus.CREATED).body(result)
    }

    @GetMapping("/{clientId}/assignments")
    @RequirePermission("user:manage")
    fun listAssignments(@PathVariable clientId: String): ResponseEntity<List<ClientAssignmentResponse>> {
        return ResponseEntity.ok(service.list(clientId))
    }

    @DeleteMapping("/{clientId}/assignments/{userId}")
    @RequirePermission("user:manage")
    fun unassign(
        @PathVariable clientId: String,
        @PathVariable userId: String
    ): ResponseEntity<Void> {
        service.unassign(clientId, userId, RequestContexts.actingUserId())
        return ResponseEntity.noContent().build()
    }

    /**
     * Clients the CALLER is personally assigned to (direct Phase-6 grant or
     * existing work-group membership). Not RBAC-gated beyond firm auth: a
     * STAFF account without `clients:read` still sees its own assignments —
     * the result is always scoped to the caller's own grants, so nothing
     * else's data is exposed.
     */
    @GetMapping("/my-clients")
    fun myClients(): ResponseEntity<List<AssignedClientResponse>> {
        val callerId = RequestContexts.actingUserId()
            ?: throw com.nexora.core.exception.AccessDeniedException("Unauthenticated")
        return ResponseEntity.ok(service.myClients(callerId))
    }
}
