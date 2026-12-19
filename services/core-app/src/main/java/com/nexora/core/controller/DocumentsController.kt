package com.nexora.core.controller

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.DuplicateDocumentRequest
import com.nexora.core.dto.DuplicateDocumentResponse
import com.nexora.core.dto.FolderResponse
import com.nexora.core.dto.MoveDocumentRequest
import com.nexora.core.dto.RenameDocumentRequest
import com.nexora.core.dto.RetentionResponse
import com.nexora.core.dto.SetRetentionRequest
import com.nexora.core.dto.DocumentResponse
import com.nexora.core.dto.DocumentVersionResponse
import com.nexora.core.dto.CreateFolderRequest
import com.nexora.core.dto.UpdateFolderRequest
import com.nexora.core.dto.CreateFinancialYearRequest
import com.nexora.core.service.DocumentOpsService
import com.nexora.core.service.FolderService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Sprint 3 — document file ops + folder tree (§7.2, §7.4, §8, §10).
 *
 * All under `client_file:write` (writes) / `client_file:read` (reads) + the
 * object-level grant on the client file (FIRM_ADMIN "*" bypasses). The
 * recycle bin + retention refusal live here; the share-link management
 * surface is on the sibling [ShareLinkController].
 */
@RestController
@RequestMapping("/api/v1/client-files/{id}")
class DocumentsController(
    private val docService: DocumentOpsService,
    private val folderService: FolderService
) {

    // ── Documents ────────────────────────────────────────────────────────────

    @GetMapping("/documents")
    @RequirePermission("client_file:read")
    fun documents(
        @PathVariable id: UUID,
        @RequestParam(required = false) folderId: String?,
        @RequestParam(defaultValue = "false") includeDeleted: Boolean,
        @RequestParam(required = false) sortBy: String?,
        @RequestParam(required = false) sortDir: String?,
        @RequestParam(defaultValue = "false") starredOnly: Boolean
    ): ResponseEntity<List<DocumentResponse>> {
        val fid = folderId?.let { UUID.fromString(it) }
        return ResponseEntity.ok(docService.list(id, fid, includeDeleted, sortBy, sortDir, starredOnly))
    }

    // ── Drive v2 (V28): status strip, favourites, bulk ops, storage, disposal ──

    /** Advance a document through the status strip (§7.2). */
    @PatchMapping("/documents/{documentId}/status")
    @RequirePermission("client_file:write")
    fun setStatus(
        @PathVariable id: UUID,
        @PathVariable documentId: UUID,
        @Valid @RequestBody request: com.nexora.core.dto.SetDocumentStatusRequest
    ): ResponseEntity<DocumentResponse> {
        return ResponseEntity.ok(docService.setDocumentStatus(documentId, request.status))
    }

    /** Star / unstar a document (Favourites, §7.2). */
    @PostMapping("/documents/{documentId}/star")
    @RequirePermission("client_file:write")
    fun toggleStar(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<DocumentResponse> {
        return ResponseEntity.ok(docService.toggleStar(documentId))
    }

    /** Bulk move: move selected documents into a folder (or the root). */
    @PostMapping("/documents/bulk/move")
    @RequirePermission("client_file:write")
    fun bulkMove(
        @PathVariable id: UUID,
        @Valid @RequestBody request: com.nexora.core.dto.BulkDocumentsRequest
    ): ResponseEntity<Map<String, Int>> {
        val ids = request.documentIds.map { UUID.fromString(it) }
        val moved = docService.bulkMove(id, ids, request.targetFolderId?.let { UUID.fromString(it) })
        return ResponseEntity.ok(mapOf("moved" to moved))
    }

    /** Bulk copy: duplicate selected documents into a target folder.
     *  Returns how many were copied + which were skipped (missing source
     *  file / foreign client file) — a broken doc never 502s the batch. */
    @PostMapping("/documents/bulk/copy")
    @RequirePermission("client_file:write")
    fun bulkCopy(
        @PathVariable id: UUID,
        @Valid @RequestBody request: com.nexora.core.dto.BulkDocumentsRequest
    ): ResponseEntity<com.nexora.core.dto.BulkResult> {
        val ids = request.documentIds.map { UUID.fromString(it) }
        val result = docService.bulkCopy(id, ids, request.targetFolderId?.let { UUID.fromString(it) })
        return ResponseEntity.ok(result)
    }

    /** Bulk soft-delete: send selected documents to the recycle bin
     *  (retention-protected ones are skipped, not deleted). */
    @PostMapping("/documents/bulk/delete")
    @RequirePermission("client_file:write")
    fun bulkDelete(
        @PathVariable id: UUID,
        @Valid @RequestBody request: com.nexora.core.dto.BulkDocumentsRequest
    ): ResponseEntity<com.nexora.core.dto.BulkResult> {
        val ids = request.documentIds.map { UUID.fromString(it) }
        return ResponseEntity.ok(docService.bulkDelete(id, ids))
    }

    /** Storage usage + firm quota for the dashboard panel (§5). */
    @GetMapping("/storage-usage")
    @RequirePermission("client_file:read")
    fun storageUsage(@PathVariable id: UUID): ResponseEntity<DocumentOpsService.StorageUsage> {
        return ResponseEntity.ok(docService.storageUsage(id))
    }

    /** Issue a deletion/disposal certificate for a recycle-bin item (§8). */
    @PostMapping("/documents/{documentId}/deletion-certificate")
    @RequirePermission("client_file:write")
    fun deletionCertificate(
        @PathVariable id: UUID,
        @PathVariable documentId: UUID
    ): ResponseEntity<com.nexora.core.dto.DeletionCertificate> {
        return ResponseEntity.ok(docService.issueDeletionCertificate(id, documentId))
    }

    /** Disposal-eligible date automation (§8): when a non-retained document
     *  becomes eligible for disposal (now + firm recovery window). */
    @GetMapping("/documents/{documentId}/disposal-eligible-date")
    @RequirePermission("client_file:read")
    fun disposalEligibleDate(@PathVariable id: UUID, @PathVariable documentId: UUID)
        : ResponseEntity<Map<String, String?>> {
        val date = docService.disposalEligibleDate(id, documentId)
        return ResponseEntity.ok(mapOf("eligibleDate" to date?.toString()))
    }

    /** Stream a specific document's bytes (Content-Disposition attachment). */
    @GetMapping("/documents/{documentId}/download")
    @RequirePermission("client_file:download")
    fun downloadDocument(
        @PathVariable id: UUID, @PathVariable documentId: UUID
    ): ResponseEntity<org.springframework.core.io.InputStreamResource> {
        val dl = docService.download(documentId)
        val resource = org.springframework.core.io.InputStreamResource(dl.stream)
        val headers = org.springframework.http.HttpHeaders().apply {
            org.springframework.http.ContentDisposition.attachment()
                .filename(dl.originalName, java.nio.charset.StandardCharsets.UTF_8)
                .build().let { set("Content-Disposition", it.toString()) }
            dl.mimeType?.let { contentType = org.springframework.http.MediaType.parseMediaType(it) }
            if (dl.sizeBytes > 0L) contentLength = dl.sizeBytes
        }
        return ResponseEntity.ok().headers(headers).body(resource)
    }

    @GetMapping("/documents/{documentId}/versions")
    @RequirePermission("client_file:read")
    fun versions(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<List<DocumentVersionResponse>> {
        return ResponseEntity.ok(docService.versions(documentId))
    }

    // ── In-app preview (Week 3 FR-05: preview without downloading first) ───

    /** Document metadata + the viewer type to open (pdf/image/docx/xlsx/
     *  unsupported). Gated on `client_file:preview` + object-level grant;
     *  records a `document.previewed` audit event. */
    @GetMapping("/documents/{documentId}/preview")
    @RequirePermission("client_file:preview")
    fun previewMeta(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<DocumentOpsService.PreviewMeta> {
        return ResponseEntity.ok(docService.previewMeta(documentId))
    }

    /** Stream a document's bytes for in-app viewing. [version] = a
     *  historical file_versions row (absent = latest). Content-Type comes
     *  from the stored mime_type; the stream is `inline` so viewers render
     *  it instead of forcing a save. Streaming keeps large files off the
     *  heap. Audits `document.previewed`. */
    @GetMapping("/documents/{documentId}/preview/stream")
    @RequirePermission("client_file:preview")
    fun previewStream(
        @PathVariable id: UUID,
        @PathVariable documentId: UUID,
        @RequestParam(required = false) version: Int?
    ): ResponseEntity<org.springframework.core.io.InputStreamResource> {
        val dl = docService.previewStream(documentId, version)
        val resource = org.springframework.core.io.InputStreamResource(dl.stream)
        val headers = org.springframework.http.HttpHeaders().apply {
            setContentDisposition(
                org.springframework.http.ContentDisposition.inline()
                    .filename(dl.originalName, java.nio.charset.StandardCharsets.UTF_8)
                    .build()
            )
            dl.mimeType?.let { contentType = org.springframework.http.MediaType.parseMediaType(it) }
            if (dl.sizeBytes > 0L) contentLength = dl.sizeBytes
        }
        return ResponseEntity.ok().headers(headers).body(resource)
    }

    /** OCR status + extracted text for one document (the "accessibility
     *  consumer" of the capture pipeline). Read-only: it SELECTs the
     *  pipeline's `document_processing_jobs` + `extraction_results` rows
     *  (both RLS-scoped to the caller's tenant, SELECT already granted to
     *  the runtime role). The UI polls this after an upload to show
     *  Processing / Completed / Failed + the extracted text. */
    @GetMapping("/documents/{documentId}/extraction")
    @RequirePermission("client_file:read")
    fun ocrExtraction(
        @PathVariable id: UUID,
        @PathVariable documentId: UUID
    ): ResponseEntity<com.nexora.core.dto.OcrExtractionResponse> {
        return ResponseEntity.ok(docService.ocrExtraction(documentId, id))
    }

    /** This document's activity feed (its audit events, newest first, with
     *  actor display names). Read-permission gated; used by the preview
     *  workspace's ACTIVITY tab. */
    @GetMapping("/documents/{documentId}/activity")
    @RequirePermission("client_file:read")
    fun activity(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<List<DocumentOpsService.DocumentActivity>> {
        return ResponseEntity.ok(docService.activity(documentId))
    }

    /** Stream a historical version's bytes (preview of an older revision;
     *  same headers/audit as the latest preview). */
    @GetMapping("/documents/{documentId}/versions/{version}/preview")
    @RequirePermission("client_file:preview")
    fun versionPreview(
        @PathVariable id: UUID,
        @PathVariable documentId: UUID,
        @PathVariable version: Int
    ): ResponseEntity<org.springframework.core.io.InputStreamResource> {
        val dl = docService.previewStream(documentId, version)
        val resource = org.springframework.core.io.InputStreamResource(dl.stream)
        val headers = org.springframework.http.HttpHeaders().apply {
            setContentDisposition(
                org.springframework.http.ContentDisposition.inline()
                    .filename(dl.originalName, java.nio.charset.StandardCharsets.UTF_8)
                    .build()
            )
            dl.mimeType?.let { contentType = org.springframework.http.MediaType.parseMediaType(it) }
            if (dl.sizeBytes > 0L) contentLength = dl.sizeBytes
        }
        return ResponseEntity.ok().headers(headers).body(resource)
    }

    /** Restore a prior version → a new latest version (history never mutated). */
    @PostMapping("/documents/{documentId}/versions/{version}/restore")
    @RequirePermission("client_file:write")
    fun restoreVersion(
        @PathVariable id: UUID, @PathVariable documentId: UUID, @PathVariable version: Int
    ): ResponseEntity<DocumentResponse> {
        return ResponseEntity.ok(docService.restoreVersion(documentId, version))
    }

    @PutMapping("/documents/{documentId}/rename")
    @RequirePermission("client_file:write")
    fun rename(
        @PathVariable id: UUID, @PathVariable documentId: UUID,
        @Valid @RequestBody request: RenameDocumentRequest
    ): ResponseEntity<DocumentResponse> {
        return ResponseEntity.ok(docService.rename(documentId, request))
    }

    @PutMapping("/documents/{documentId}/move")
    @RequirePermission("client_file:write")
    fun move(
        @PathVariable id: UUID, @PathVariable documentId: UUID,
        @Valid @RequestBody request: MoveDocumentRequest
    ): ResponseEntity<DocumentResponse> {
        return ResponseEntity.ok(docService.move(documentId, request))
    }

    /**
     * Duplicate (copy) a document. `folderId` is optional: omit it to keep the
     * copy beside its original, or pass a destination folder (which must live
     * in the document's own client file — the backend validates that and
     * rejects cross-client destinations). The original is left untouched.
     */
    @PostMapping("/documents/{documentId}/duplicate")
    @RequirePermission("client_file:write")
    fun duplicate(
        @PathVariable id: UUID, @PathVariable documentId: UUID,
        @Valid @RequestBody request: DuplicateDocumentRequest
    ): ResponseEntity<DuplicateDocumentResponse> {
        return ResponseEntity.status(HttpStatus.CREATED).body(docService.duplicate(documentId, request))
    }

    // ── Recycle bin + retention (§7.4, §8) ──────────────────────────────────

    /** Soft delete → recycle bin. 409 when the document is under retention. */
    @DeleteMapping("/documents/{documentId}")
    @RequirePermission("client_file:write")
    fun delete(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<RetentionResponse> {
        return ResponseEntity.ok(docService.delete(id, documentId))
    }

    /** Restore a soft-deleted document. */
    @PostMapping("/documents/{documentId}/restore")
    @RequirePermission("client_file:write")
    fun restore(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<DocumentResponse> {
        return ResponseEntity.ok(docService.restore(id, documentId))
    }

    /** The client file's recycle bin (soft-deleted documents). */
    @GetMapping("/recycle-bin")
    @RequirePermission("client_file:read")
    fun recycleBin(@PathVariable id: UUID): ResponseEntity<List<DocumentResponse>> {
        return ResponseEntity.ok(docService.recycleBin(id))
    }

    /** Permanently purge a recycle-bin item unless it is under active retention. */
    @DeleteMapping("/documents/{documentId}/purge")
    @RequirePermission("client_file:write")
    fun purge(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<RetentionResponse> {
        return ResponseEntity.ok(docService.purge(id, documentId))
    }

    // ── Retention (§8) ──────────────────────────────────────────────────────

    @PostMapping("/documents/{documentId}/retention")
    @RequirePermission("client_file:write")
    fun setRetention(
        @PathVariable id: UUID, @PathVariable documentId: UUID,
        @Valid @RequestBody request: SetRetentionRequest
    ): ResponseEntity<RetentionResponse> {
        return ResponseEntity.ok(docService.setRetention(documentId, request))
    }

    @DeleteMapping("/documents/{documentId}/retention")
    @RequirePermission("client_file:write")
    fun clearRetention(@PathVariable id: UUID, @PathVariable documentId: UUID): ResponseEntity<RetentionResponse> {
        return ResponseEntity.ok(docService.clearRetention(documentId))
    }

    // ── Folder tree (§7.2) ──────────────────────────────────────────────────

    @GetMapping("/folders")
    @RequirePermission("client_file:read")
    fun folderTree(@PathVariable id: UUID): ResponseEntity<List<FolderResponse>> {
        return ResponseEntity.ok(folderService.tree(id))
    }

    @GetMapping("/folder-categories")
    @RequirePermission("client_file:read")
    fun folderCategories(@PathVariable id: UUID): ResponseEntity<List<com.nexora.core.dto.DocumentCategoryResponse>> =
        ResponseEntity.ok(folderService.categories(id))

    @PostMapping("/financial-years")
    @RequirePermission("client_file:write")
    fun createFinancialYear(
        @PathVariable id: UUID,
        @Valid @RequestBody request: CreateFinancialYearRequest
    ): ResponseEntity<List<FolderResponse>> =
        ResponseEntity.status(HttpStatus.CREATED).body(folderService.createFinancialYear(id, request.startYear))

    @PostMapping("/folders")
    @RequirePermission("client_file:write")
    fun createFolder(
        @PathVariable id: UUID,
        @Valid @RequestBody request: CreateFolderRequest
    ): ResponseEntity<FolderResponse> {
        return ResponseEntity.status(HttpStatus.CREATED).body(folderService.create(id, request))
    }

    @PutMapping("/folders/{folderId}")
    @RequirePermission("client_file:write")
    fun updateFolder(
        @PathVariable id: UUID, @PathVariable folderId: UUID,
        @Valid @RequestBody request: UpdateFolderRequest
    ): ResponseEntity<FolderResponse> {
        return ResponseEntity.ok(folderService.update(id, folderId, request))
    }

    @DeleteMapping("/folders/{folderId}")
    @RequirePermission("client_file:write")
    fun deleteFolder(@PathVariable id: UUID, @PathVariable folderId: UUID): ResponseEntity<Void> {
        folderService.deleteEmpty(id, folderId)
        return ResponseEntity.noContent().build()
    }
}
