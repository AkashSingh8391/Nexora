package com.haawks.core.controller

import com.haawks.core.api.middleware.RequirePermission
import com.haawks.core.dto.ChangeClientStatusRequest
import com.haawks.core.dto.ClientActivitiesRequest
import com.haawks.core.dto.ClientActivitiesResponse
import com.haawks.core.dto.ClientFileResponse
import com.haawks.core.dto.ClientLifecycleResponse
import com.haawks.core.dto.ClientListRequest
import com.haawks.core.dto.ClientListResponse
import com.haawks.core.dto.ClientResponse
import com.haawks.core.dto.CreateClientRequest
import com.haawks.core.dto.UpdateClientRequest
import com.haawks.core.service.ClientService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.UUID

@RestController
@RequestMapping("/api/v1/clients")
class ClientController(
    private val service: ClientService,
    private val clientFileService: com.haawks.core.service.ClientFileService,
    private val activityService: com.haawks.core.service.ClientActivityService
) {

    @PostMapping
    @RequirePermission("clients:write")
    fun create(@Valid @RequestBody request: CreateClientRequest): ResponseEntity<ClientResponse> {
        val created = service.create(request)
        return ResponseEntity.status(HttpStatus.CREATED).body(created)
    }

    @GetMapping
    @RequirePermission("clients:read")
    fun list(@Valid request: ClientListRequest): ResponseEntity<ClientListResponse> {
        return ResponseEntity.ok(service.list(request))
    }

    @GetMapping("/{clientId}")
    @RequirePermission("clients:read")
    fun get(@PathVariable clientId: String): ResponseEntity<ClientResponse> {
        return ResponseEntity.ok(service.getById(clientId))
    }

    @PutMapping("/{clientId}")
    @RequirePermission("clients:write")
    fun update(@PathVariable clientId: String, @Valid @RequestBody request: UpdateClientRequest): ResponseEntity<ClientResponse> {
        val updated = service.update(clientId, request)
        return ResponseEntity.ok(updated)
    }

    // ── Phase 4: status & archive lifecycle (Firm Admin only) ───────────────

    @PatchMapping("/{clientId}/status")
    @RequirePermission("clients:manage")
    fun changeStatus(
        @PathVariable clientId: String,
        @Valid @RequestBody request: ChangeClientStatusRequest
    ): ResponseEntity<ClientLifecycleResponse> {
        return ResponseEntity.ok(service.changeStatus(clientId, request))
    }

    @PostMapping("/{clientId}/archive")
    @RequirePermission("clients:manage")
    fun archive(@PathVariable clientId: String): ResponseEntity<ClientLifecycleResponse> {
        return ResponseEntity.ok(service.archive(clientId))
    }

    @PostMapping("/{clientId}/restore")
    @RequirePermission("clients:manage")
    fun restore(
        @PathVariable clientId: String,
        @RequestParam(required = false) targetStatus: String?
    ): ResponseEntity<ClientLifecycleResponse> {
        return ResponseEntity.ok(service.restore(clientId, targetStatus))
    }

    // ── Phase 5: dedicated client file ──────────────────────────────────────

    /**
     * The client's dedicated (matter_ref = 'DEFAULT') client file, with its
     * folders. Self-healing: a legacy client without a file gets one here.
     * The service also enforces the object-level grant model (staff need a
     * read grant or the firm-admin wildcard).
     */
    @GetMapping("/{clientId}/file")
    @RequirePermission("client_file:read")
    fun dedicatedFile(@PathVariable clientId: String): ResponseEntity<ClientFileResponse> {
        return ResponseEntity.ok(clientFileService.getByClient(UUID.fromString(clientId)))
    }

    // ── Phase 7: activity / audit history ───────────────────────────────────

    /**
     * The client's tamper-evident activity history (chronological, paginated).
     * Read-only projection over the shared audit chain: firm admins see
     * every client; staff/partners only clients they can access (assignment
     * grants or work-group membership). Each item carries `chainSeq` +
     * `eventHash` for integrity verification against the full chain.
     */
    @GetMapping("/{clientId}/activities")
    @RequirePermission("clients:read")
    fun activities(
        @PathVariable clientId: String,
        @Valid request: ClientActivitiesRequest
    ): ResponseEntity<ClientActivitiesResponse> {
        return ResponseEntity.ok(activityService.activities(clientId, request))
    }
}
