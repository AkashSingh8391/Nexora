package com.nexora.core.controller

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.ClientFileResponse
import com.nexora.core.dto.CreateClientFileRequest
import com.nexora.core.dto.OcrExtractionResponse
import com.nexora.core.service.ClientFileService
import com.nexora.core.service.DocumentOpsService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/client-files")
class ClientFilesController(private val service: ClientFileService) {

    @PostMapping
    @RequirePermission("client_file:write")
    fun create(@Valid @RequestBody request: CreateClientFileRequest): ResponseEntity<ClientFileResponse> {
        val created = service.create(request)
        return ResponseEntity.status(HttpStatus.CREATED).body(created)
    }

    @GetMapping("/{id}")
    @RequirePermission("client_file:read")
    fun get(@PathVariable id: java.util.UUID): ResponseEntity<ClientFileResponse> {
        return ResponseEntity.ok(service.get(id))
    }

    @GetMapping
    @RequirePermission("client_file:read")
    fun list(): ResponseEntity<List<ClientFileResponse>> {
        return ResponseEntity.ok(service.list())
    }

    // ── Preview / download / export (§405: permission before every exposure) ──

    @GetMapping("/{id}/preview")
    @RequirePermission("client_file:preview")
    fun preview(@PathVariable id: java.util.UUID): ResponseEntity<Map<String, Any?>> {
        val meta = service.preview(id)
        return ResponseEntity.ok(meta)
    }

    @GetMapping("/{id}/download")
    @RequirePermission("client_file:download")
    fun download(@PathVariable id: java.util.UUID): ResponseEntity<Map<String, Any?>> {
        service.get(id) // object-level read grant check
        return ResponseEntity.ok(service.download(id))
    }

    // ── Document storage (Sprint 3: real multipart upload + streaming download) ──

    /** Multipart upload of one document into the client file. The service
     *  enforces role-level (`client_file:write`) + object-level grant +
     *  size cap (413) + tenant-scoped storage key, then compensates the
     *  stored object if the metadata insert fails.
     *
     *  [folderId] (optional form field) places the document inside a folder
     *  of THIS client file; absent or blank = the file's root. */
    @PostMapping("/{id}/upload")
    @RequirePermission("client_file:write")
    fun upload(
        @PathVariable id: java.util.UUID,
        @RequestPart("file") file: org.springframework.web.multipart.MultipartFile,
        @RequestParam folderId: String? = null
    ): ResponseEntity<com.nexora.core.dto.DocumentUploadResponse> {
        val targetFolder = folderId?.takeIf { it.isNotBlank() }?.let { java.util.UUID.fromString(it) }
        val resp = service.upload(id, file, targetFolder)
        return ResponseEntity.status(HttpStatus.CREATED).body(resp)
    }

    /** Stream the latest document of the client file back, with proper
     *  content headers. The service runs the full authz chain and returns
     *  the live storage stream; the controller closes it on the way out. */
    @GetMapping("/{id}/files/download")
    @RequirePermission("client_file:download")
    fun downloadDocument(
        @PathVariable id: java.util.UUID
    ): ResponseEntity<org.springframework.core.io.InputStreamResource> {
        val dl = service.downloadDocument(id)
        val resource = org.springframework.core.io.InputStreamResource(dl.contentStream)
        val headers = org.springframework.http.HttpHeaders().apply {
            setContentDisposition(
                org.springframework.http.ContentDisposition.attachment().filename(dl.originalName).build()
            )
            dl.mimeType?.let { contentType = org.springframework.http.MediaType.parseMediaType(it) }
            if (dl.sizeBytes > 0L) contentLength = dl.sizeBytes
        }
        return ResponseEntity.ok().headers(headers).body(resource)
    }

    @GetMapping("/{id}/export")
    @RequirePermission("client_file:export")
    fun export(@PathVariable id: java.util.UUID): ResponseEntity<Map<String, Any?>> {
        service.get(id) // object-level read grant check
        return ResponseEntity.ok(service.export(id))
    }
}

/**
 * Phase 1 / MVP PRD §6.7 Mode A: GENERAL INBOX TRAY upload.
 *
 * `POST /api/v1/inbox/upload` accepts one document with NO client-file
 * pre-assignment. Tenant + firm come EXCLUSIVELY from the caller-verified
 * JWT context (JwtContextFilter → TenantContext); the request carries no
 * tenant/firm/client/folder identifiers to trust. Authorization is the
 * role-level `client_file:write` capability + the live active-account
 * check (no object-level client-file grant applies — there is no client
 * file). The document lands as a firm-storage row (`files.client_file_id
 * = NULL`, `upload_source = 'inbox'`) and enters the same capture
 * workflow; the pipeline classifies it and matches a client later.
 *
 * The inbox READ surface (listing unfiled documents) is a separate task
 * and not implemented here.
 */
@RestController
@RequestMapping("/api/v1/inbox")
class InboxController(
    private val service: ClientFileService,
    private val docService: DocumentOpsService
) {

    /** Multipart upload of one document into the firm's general inbox tray.
     *  An optional `folderId` form field targets a FIRM-LEVEL inbox folder
     *  (client_file_id NULL) in the caller's own tenant + firm; it is
     *  validated inside the service before any storage write. The service
     *  enforces role-level (`client_file:write`) + active account + size cap
     *  (413) + SHA-256 / magic-byte gate, then the tenant/firm-scoped
     *  storage-first compensation, the NULL-client-file insert, and the
     *  `upload_source='inbox'` capture registration. */
    @PostMapping("/upload")
    @RequirePermission("client_file:write")
    fun upload(
        @RequestPart("file") file: org.springframework.web.multipart.MultipartFile,
        @RequestParam folderId: String? = null
    ): ResponseEntity<com.nexora.core.dto.DocumentUploadResponse> {
        val targetFolder = folderId?.takeIf { it.isNotBlank() }?.let { java.util.UUID.fromString(it) }
        val resp = service.uploadInbox(file, targetFolder)
        return ResponseEntity.status(HttpStatus.CREATED).body(resp)
    }

    /** General Inbox READ surface — the firm's unfiled documents (Mode A
     *  tray), newest first. These rows have `client_file_id IS NULL`; the
     *  service enforces the active-account gate + the caller's tenant/firm
     *  context (cross-firm inbox rows are never returned). Filing a document
     *  into a client file removes it from this listing.
     *
     *  PRD §10: each row also carries the capture pipeline's matching /
     *  review / filing read surface ([com.nexora.core.dto.InboxDocumentResponse.matching])
     *  — suggested client + matching status + confidence + extracted
     *  matching info + the review-required reason + the final assigned
     *  client + final location, all from REAL pipeline rows (no mocks). */
    @GetMapping("/documents")
    @RequirePermission("client_file:read")
    fun documents(
        @RequestParam(defaultValue = "false") includeDeleted: Boolean
    ): ResponseEntity<List<com.nexora.core.dto.InboxDocumentResponse>> {
        return ResponseEntity.ok(docService.inboxDocuments(includeDeleted))
    }

    /** General Inbox READ surface (the "Extracted Text" tab): OCR status +
     *  extracted text for one inbox document. The path has NO client file —
     *  the document's `client_file_id` is NULL — so authorization is the inbox
     *  model: the `client_file:read` role gate + an active, tenant/firm-bound
     *  caller (no object-level client-file grant applies). Both read tables
     *  (`files`, `extraction_results`) are RLS-scoped to the caller's tenant
     *  + firm, so a foreign / cross-firm document is a clean 404. */
    @GetMapping("/documents/{documentId}/extraction")
    @RequirePermission("client_file:read")
    fun extraction(@PathVariable documentId: java.util.UUID): ResponseEntity<OcrExtractionResponse> {
        return ResponseEntity.ok(docService.inboxOcrExtraction(documentId))
    }
}
