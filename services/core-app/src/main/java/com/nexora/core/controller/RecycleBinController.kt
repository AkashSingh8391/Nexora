package com.nexora.core.controller

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.PurgeAllResponse
import com.nexora.core.dto.RecycleBinBulkRequest
import com.nexora.core.dto.RecycleBinPage
import com.nexora.core.dto.RestoreAllResponse
import com.nexora.core.service.DocumentOpsService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Firm-level recycle bin — the aggregate view of every soft-deleted
 * document the caller can read across the firm's client files (the
 * "Recycle Bin" workspace page). Per-item restore/purge stay on the
 * per-file [DocumentsController] routes; this surface adds the batch
 * "purge all" (below). Retention behaviour is unchanged: items under
 * retention refuse purge and are skipped + reported, never forced.
 *
 * Sorting: `sortBy` ∈ {deletedDate (default), name, clientName, deletedBy},
 * `sortDirection` ∈ {DESC (default = newest-first), ASC}. Pagination is
 * stable via the `f.deleted_at DESC` tiebreaker; "Deleted By" is derived
 * from the audit chain, never from a stored column.
 *
 * Gated on `client_file:read` (the same capability the per-file list
 * needs) + the caller's object-level grants: only client files the
 * caller can actually read are queried. Purge-all additionally needs
 * `client_file:write` (and per-file write grants — read-only users see
 * every item skipped, nothing purged).
 */
@RestController
@RequestMapping("/api/v1/recycle-bin")
class RecycleBinController(private val service: DocumentOpsService) {

    @GetMapping
    @RequirePermission("client_file:read")
    fun page(
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
        @RequestParam(defaultValue = "deletedDate") sortBy: String,
        @RequestParam(defaultValue = "DESC") sortDirection: String
    ): ResponseEntity<RecycleBinPage> {
        return ResponseEntity.ok(service.firmRecycleBin(page, size, sortBy, sortDirection))
    }

    /**
     * Firm-level "purge all" (head "Delete all"): permanently deletes every
     * restorable, writable soft-deleted document the caller can reach;
     * retention-protected and non-writable items are skipped, never
     * deleted. [request.documentIds] scopes the batch to a selection; an
     * empty/absent body means every item the caller can reach.
     */
    @PostMapping("/purge-all")
    @RequirePermission("client_file:write")
    fun purgeAll(
        @org.springframework.web.bind.annotation.RequestBody(required = false) request: RecycleBinBulkRequest?
    ): ResponseEntity<PurgeAllResponse> {
        return ResponseEntity.ok(service.purgeAll(request ?: RecycleBinBulkRequest()))
    }

    /**
     * Firm-level "restore all" (head "Restore all"): restores every
     * restorable, writable soft-deleted document in the caller's client
     * files back to its original folder. [request.documentIds] scopes the
     * batch to a selection; retention-protected and non-writable items
     * are skipped, never forced.
     */
    @PostMapping("/restore-all")
    @RequirePermission("client_file:write")
    fun restoreAll(
        @org.springframework.web.bind.annotation.RequestBody(required = false) request: RecycleBinBulkRequest?
    ): ResponseEntity<RestoreAllResponse> {
        return ResponseEntity.ok(service.restoreAll(request ?: RecycleBinBulkRequest()))
    }
}
