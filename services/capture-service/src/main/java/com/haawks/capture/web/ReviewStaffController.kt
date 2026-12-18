package com.haawks.capture.web

import com.haawks.capture.confidence.ConfidenceRecord
import com.haawks.capture.correction.CorrectionService
import com.haawks.capture.correction.CorrectionStore.CorrectionRow
import com.haawks.capture.filing.FilingMethod
import com.haawks.capture.filing.FilingService
import com.haawks.capture.review.ReviewQueueService
import com.haawks.capture.review.ReviewStatus
import com.haawks.capture.storage.DocumentTooLargeException
import com.haawks.capture.store.DocumentUnavailableException
import com.haawks.capture.store.DocumentReviewQueueStore.QueueRow
import com.haawks.capture.store.UnknownDocumentException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * The staff-facing REST facade over the Week-4 review/correction/approval/
 * filing services (D-003). This is the API surface the frontend
 * review-queue (today a documented session mock) and staff UIs call; it adds
 * NO new authorisation — every call binds the acting tenant/firm ONLY from
 * the verified JWT ([JwtContextFilter]) and then runs the SAME service
 * calls, capability gates and RLS-scoped store SQL as the pipeline does.
 *
 * Endpoints (all require a valid Bearer token; no tenant/firm headers read):
 *  GET  /api/v1/staff/review-queue?status=…      paged worklist (read-capability gated)
 *    ·   filters: search / docType / category / client / reason / minConfidence / from / to / page / size
 *  GET  /api/v1/staff/review-queue/pending       the default open worklist
 *  GET  /api/v1/staff/review-queue/{documentId}  detail + confidence snapshot
 *  GET  /api/v1/staff/review-queue/{documentId}/document      original-document info
 *  GET  /api/v1/staff/review-queue/{documentId}/ocr-text      extracted OCR text
 *  GET  /api/v1/staff/review-queue/{documentId}/metadata      extracted metadata
 *  GET  /api/v1/staff/review-queue/{documentId}/classification  result + alternatives
 *  GET  /api/v1/staff/review-queue/{documentId}/history         per-document review trail
 *  GET  /api/v1/staff/review-queue/{documentId}/preview         original bytes (inline)
 *  POST /api/v1/staff/review-queue/{documentId}/claim
 *  POST /api/v1/staff/review-queue/{documentId}/decision   approve/reject/correct
 *  POST /api/v1/staff/review-queue/{documentId}/approve   idempotent approval
 *  POST /api/v1/staff/documents/{documentId}/corrections  staff metadata correction
 *  GET  /api/v1/staff/documents/{documentId}/corrections  correction history
 *  POST /api/v1/staff/documents/{documentId}/file         trigger / retry filing
 *  GET  /api/v1/staff/documents/{documentId}/filing-location
 */
@RestController
@RequestMapping("/api/v1/staff")
class ReviewStaffController(
    private val reviewQueue: ReviewQueueService,
    private val corrections: CorrectionService,
    private val filing: FilingService
) {

    // ── review queue ──────────────────────────────────────────────────────

    /**
     * The paged, filterable worklist (Phase 5 §3). Rows come back as
     * `{ items, total, page, size }` where `total` counts the FILTERED set,
     * so the UI paginates against the filtered worklist, not the whole firm.
     * `status` (empty ⇒ PENDING+IN_REVIEW open worklist) plus search /
     * docType / category / client / minConfidence / from / to are all ANDed.
     */
    @GetMapping("/review-queue")
    fun pending(
        request: HttpServletRequest,
        @RequestParam("status", required = false) statuses: Set<ReviewStatus> = emptySet(),
        @RequestParam("search", required = false) search: String?,
        @RequestParam("docType", required = false) docType: String?,
        @RequestParam("category", required = false) category: String?,
        @RequestParam("client", required = false) client: String?,
        @RequestParam("reason", required = false) reason: String?,
        @RequestParam("minConfidence", required = false) minConfidence: Double?,
        @RequestParam("from", required = false) from: String?,
        @RequestParam("to", required = false) to: String?,
        @RequestParam("page", required = false, defaultValue = "0") page: Int,
        @RequestParam("size", required = false, defaultValue = "20") size: Int
    ): Map<String, Any?> {
        val result = reviewQueue.listPage(
            tenantId = actingTenant(request), firmId = actingFirm(request), reviewerUserId = actingUser(request),
            statuses = statuses, search = search, docType = docType, category = category,
            client = client, reason = reason, minConfidence = minConfidence,
            from = from?.let { java.time.Instant.parse(it) },
            to = to?.let { java.time.Instant.parse(it) },
            page = page, size = size
        )
        // The rows carry client IDS only — resolve names server-side (the
        // brief's "Client" column + "never trust frontend IDs", §7). Same
        // read-capability gate as the list itself; the map is for THIS firm.
        val clientNames = reviewQueue.batchClientNames(
            actingTenant(request), actingFirm(request), actingUser(request)
        )
        return mapOf(
            "items" to queueRows(result.rows, request, clientNames),
            "clientNames" to clientNames,
            "total" to result.total,
            "page" to result.page,
            "size" to result.size
        )
    }

    /**
     * The firm's live client names, id → display name (Phase 5 §4): the
     * source for the "Client" filter dropdown AND the name labels the list
     * rows show for `suggestedClientId` / `assignedClientId`. One firm-
     * scoped read — the frontend never resolves ids on its own (§7).
     */
    @GetMapping("/review-queue/clients")
    fun queueClients(request: HttpServletRequest): Map<String, String> =
        reviewQueue.batchClientNames(actingTenant(request), actingFirm(request), actingUser(request))

    /** The default open worklist (PENDING + IN_REVIEW) as a plain list —
     *  kept in its pre-Phase-5 shape; the filterable/paged listing is
     *  [pending] above. */
    @GetMapping("/review-queue/pending")
    fun pendingDefault(request: HttpServletRequest): List<Map<String, Any?>> = queueRows(
        reviewQueue.pending(actingTenant(request), actingFirm(request), actingUser(request)), request
    )

    @GetMapping("/review-queue/{documentId}")
    fun detail(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> {
        val d = reviewQueue.viewDetail(actingTenant(request), actingFirm(request), documentId, actingUser(request))
        return mapOf(
            "item" to queueRow(d.queue, request),
            "confidenceRecord" to d.confidence?.let { confidenceRecordMap(it) }
        )
    }

    /** Original-document info for the review screen (Phase 5 §3). */
    @GetMapping("/review-queue/{documentId}/document")
    fun documentInfo(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> =
        reviewQueue.documentInfo(actingTenant(request), actingFirm(request), documentId, actingUser(request))

    /** The document's latest OCR extraction — combined text + per-page state. */
    @GetMapping("/review-queue/{documentId}/ocr-text")
    fun ocrText(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> =
        reviewQueue.ocrText(actingTenant(request), actingFirm(request), documentId, actingUser(request))

    /** The document's extracted metadata + OCR provenance. */
    @GetMapping("/review-queue/{documentId}/metadata")
    fun extractedMetadata(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> =
        reviewQueue.extractedMetadata(actingTenant(request), actingFirm(request), documentId, actingUser(request))

    /** The classification + matching result incl. every viable client alternative. */
    @GetMapping("/review-queue/{documentId}/classification")
    fun classification(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> =
        reviewQueue.classification(actingTenant(request), actingFirm(request), documentId, actingUser(request))

    /** This document's sealed review/filing audit trail, newest first. */
    @GetMapping("/review-queue/{documentId}/history")
    fun history(
        @PathVariable documentId: String,
        @RequestParam("limit", required = false, defaultValue = "100") limit: Int,
        request: HttpServletRequest
    ): Map<String, Any?> = mapOf(
        "documentId" to documentId,
        "events" to reviewQueue.documentReviewHistory(
            actingTenant(request), actingFirm(request), documentId, actingUser(request), limit)
    )

    /**
     * The document's ORIGINAL BYTES, inline — the review screen's preview
     * (Phase 5 §5-A). Content-type from the `files` row; a missing object
     * is a 404, an oversize one a 413 — honest codes, never a 500.
     */
    @GetMapping("/review-queue/{documentId}/preview")
    fun preview(@PathVariable documentId: String, request: HttpServletRequest): ResponseEntity<ByteArray> {
        val (info, bytes) = reviewQueue.previewDocument(
            actingTenant(request), actingFirm(request), documentId, actingUser(request))
        val mediaType = (info.mimeType ?: "application/octet-stream").let {
            try { MediaType.parseMediaType(it) } catch (_: Exception) { MediaType.APPLICATION_OCTET_STREAM }
        }
        return ResponseEntity.ok()
            .contentType(mediaType)
            .header("Content-Disposition", "inline; filename=\"${info.originalName ?: documentId}\"")
            .header("Content-Length", bytes.size.toString())
            .body(bytes)
    }

    @PostMapping("/review-queue/{documentId}/claim")
    fun claim(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> =
        queueRow(reviewQueue.claim(actingTenant(request), actingFirm(request), documentId, actingUser(request)), request)

    @PostMapping("/review-queue/{documentId}/decision")
    fun decide(
        @PathVariable documentId: String,
        @RequestBody body: DecisionRequest,
        request: HttpServletRequest
    ): Map<String, Any?> {
        val row = reviewQueue.decide(
            tenantId = actingTenant(request),
            firmId = actingFirm(request),
            documentId = documentId,
            decision = body.decision,
            reviewerUserId = actingUser(request),
            assignedClientId = body.assignedClientId,
            assignedDocumentType = body.assignedDocumentType,
            assignedCategory = body.assignedCategory,
            notes = body.notes
        )
        return queueRow(row, request)
    }

    @PostMapping("/review-queue/{documentId}/approve")
    fun approve(@PathVariable documentId: String, request: HttpServletRequest): Map<String, Any?> {
        val row = reviewQueue.approve(actingTenant(request), actingFirm(request), documentId, actingUser(request))
        return queueRow(row, request)
    }

    /**
     * H4 bulk assignment: assign a client +/or category to SEVERAL open
     * review-queue items in one call. Per-document outcomes (success + the
     * resulting status, or the failure reason) come back so the UI can show
     * partial failures; a per-document failure never rolls back the others.
     * Permissions + firm scope are validated per document through the same
     * `decide` path, so no cross-firm / unauthorized item can be assigned.
     */
    @PostMapping("/review-queue/bulk-assign")
    fun bulkAssign(
        @RequestBody body: BulkAssignRequest,
        request: HttpServletRequest
    ): Map<String, Any> {
        val assignments = body.items.associate { item ->
            item.documentId to ReviewQueueService.BulkAssignment(
                assignedClientId = item.assignedClientId,
                assignedDocumentType = item.assignedDocumentType,
                assignedCategory = item.assignedCategory,
                decision = item.decision
            )
        }
        val outcomes = reviewQueue.bulkAssign(
            tenantId = actingTenant(request),
            firmId = actingFirm(request),
            reviewerUserId = actingUser(request),
            assignments = assignments,
            notes = body.notes
        )
        return mapOf(
            "total" to outcomes.size,
            "succeeded" to outcomes.count { it.success },
            "failed" to outcomes.count { !it.success },
            "results" to outcomes.map { mapOf(
                "documentId" to it.documentId,
                "success" to it.success,
                "status" to it.status,
                "error" to it.error
            ) }
        )
    }

    // ── staff correction (§2) ─────────────────────────────────────────────

    @PostMapping("/documents/{documentId}/corrections")
    fun correct(
        @PathVariable documentId: String,
        @RequestBody body: CorrectionRequest,
        request: HttpServletRequest
    ): Map<String, Any?> {
        reviewQueue.checkDocument(actingTenant(request), actingFirm(request), documentId, actingUser(request), true)
        val row = corrections.correctMetadata(
            tenantId = actingTenant(request),
            firmId = actingFirm(request),
            documentId = documentId,
            field = body.field,
            value = body.value,
            reason = body.reason,
            staffUserId = actingUser(request)
        )
        return correctionMap(row)
    }

    @GetMapping("/documents/{documentId}/corrections")
    fun correctionHistory(@PathVariable documentId: String, request: HttpServletRequest): List<Map<String, Any?>> =
        reviewQueue.checkDocument(actingTenant(request), actingFirm(request), documentId, actingUser(request)).let {
            corrections.history(actingTenant(request), actingFirm(request), documentId).map(::correctionMap)
        }

    // ── filing (§12/§13) ──────────────────────────────────────────────────

    @PostMapping("/documents/{documentId}/file")
    fun file(
        @PathVariable documentId: String,
        @RequestBody body: FileRequest?,
        request: HttpServletRequest
    ): FilingService.FilingOutcome {
        reviewQueue.checkDocument(actingTenant(request), actingFirm(request), documentId, actingUser(request), true)
        val method = body?.method ?: FilingMethod.STAFF_ASSISTED
        return filing.file(
            tenantId = actingTenant(request),
            firmId = actingFirm(request),
            documentId = documentId,
            method = method,
            actorUserId = actingUser(request)
        )
    }

    @GetMapping("/documents/{documentId}/filing-location")
    fun filingLocation(@PathVariable documentId: String, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        reviewQueue.checkDocument(actingTenant(request), actingFirm(request), documentId, actingUser(request), false)
        val row = filing.location(actingTenant(request), actingFirm(request), documentId)
            // A document can be in the review queue before approval creates
            // its filing row. Return an explicit empty state instead of a 404
            // so normal review-page polling does not surface as a console error.
            ?: return ResponseEntity.ok(
                mapOf(
                    "documentId" to documentId,
                    "status" to "NOT_STARTED",
                    "finalFolderId" to null,
                    "finalFolderPath" to null,
                    "financialYear" to null,
                    "method" to null,
                    "originalStorageKey" to null,
                    "filedAt" to null,
                    "lastError" to null
                )
            )
        return ResponseEntity.ok(
            mapOf(
                "documentId" to row.documentId,
                "status" to row.status.name,
                "finalFolderId" to row.finalFolderId,
                "finalFolderPath" to row.finalFolderPath,
                "financialYear" to row.financialYear,
                "method" to row.method?.name,
                "originalStorageKey" to row.originalStorageKey,
                "filedAt" to row.filedAt?.toString(),
                "lastError" to row.lastError
            )
        )
    }

    // ── request bodies (small, explicit; unknown fields are rejected by
    //    Spring's default deserialisation config on the service boundary) ──

    data class DecisionRequest(
        val decision: ReviewStatus,
        val assignedClientId: String? = null,
        val assignedDocumentType: String? = null,
        val assignedCategory: String? = null,
        val notes: String? = null
    )

    data class CorrectionRequest(
        val field: String,
        val value: String,
        val reason: String? = null
    )

    data class FileRequest(
        val method: FilingMethod = FilingMethod.STAFF_ASSISTED
    )

    /** H4 bulk-assignment request: one entry per open queue item. The
     *  decision defaults to CORRECTED (assigning client/category IS a
     *  correction); pass APPROVED/REJECTED per item to bulk-confirm or
     *  bulk-reject instead. */
    data class BulkAssignItem(
        val documentId: String,
        val decision: ReviewStatus? = null,
        val assignedClientId: String? = null,
        val assignedDocumentType: String? = null,
        val assignedCategory: String? = null
    )

    data class BulkAssignRequest(
        val items: List<BulkAssignItem>,
        val notes: String? = null
    )

    // ── context: ONLY from the verified JWT attributes (never X-* headers) ─

    private fun actingTenant(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.tenant") as? String) {
            "Missing authenticated tenant context — a valid Bearer token is required"
        }

    private fun actingFirm(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.firm") as? String) {
            "Missing authenticated firm context — a valid Bearer token is required"
        }

    private fun actingUser(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.user") as? String) {
            "Missing authenticated user context — a valid Bearer token is required"
        }

    /** Legacy bare list (`/review-queue/pending` + the decision/claim
     *  responses) — client ids only, no name resolution. */
    private fun queueRows(rows: List<QueueRow>, request: HttpServletRequest) =
        rows.map { queueRow(it, request) }

    private fun queueRow(row: QueueRow, request: HttpServletRequest): Map<String, Any?> =
        queueRow(row, request, emptyMap())

    private fun queueRows(rows: List<QueueRow>, request: HttpServletRequest, clientNames: Map<String, String>) =
        rows.map { queueRow(it, request, clientNames) }

    /** A list row with the firm's client ids resolved to display names
     *  (the paged worklist only — the name map comes from `clientsForFirm`). */
    private fun queueRow(
        row: QueueRow,
        request: HttpServletRequest,
        clientNames: Map<String, String>
    ): Map<String, Any?> =
        mapOf(
            "id" to row.id,
            "documentId" to row.documentId,
            "originalFilename" to row.originalFilename,
            "documentType" to row.documentType,
            "category" to row.category,
            "metadata" to row.metadataJson,
            "classificationConfidence" to row.classificationConfidence,
            "clientMatchingConfidence" to row.clientMatchingConfidence,
            "suggestedClientId" to row.suggestedClientId,
            "suggestedClientName" to (row.suggestedClientId?.let(clientNames::get)),
            "reviewReason" to row.reviewReason,
            "status" to row.status.name,
            "assignedClientId" to row.assignedClientId,
            "assignedClientName" to (row.assignedClientId?.let(clientNames::get)),
            "assignedDocumentType" to row.assignedDocumentType,
            "assignedCategory" to row.assignedCategory,
            "reviewerUserId" to row.reviewerUserId,
            "reviewNotes" to row.reviewNotes,
            "enqueuedAt" to row.enqueuedAt?.toString(),
            "reviewedAt" to row.reviewedAt?.toString(),
            "updatedAt" to row.updatedAt?.toString()
        )

    private fun correctionMap(row: CorrectionRow) =
        mapOf(
            "documentId" to row.documentId,
            "field" to row.field,
            "originalValue" to row.originalValue,
            "correctedValue" to row.correctedValue,
            "correctedBy" to row.correctedBy,
            "reason" to row.reason,
            "version" to row.version,
            "correctedAt" to row.correctedAt?.toString()
        )

    /**
     * The persisted §6 confidence snapshot, projected to a flat, frontend-friendly
     * shape (the two confidences stay SEPARATE in the payload — no blended score).
     */
    private fun confidenceRecordMap(record: ConfidenceRecord): Map<String, Any?> {
        val ev = record.confidenceEvaluation
        val rd = record.review
        return mapOf(
            "documentId" to record.documentId,
            "classificationConfidence" to ev.classificationConfidence,
            "clientMatchingConfidence" to ev.clientMatchingConfidence,
            "overallDecision" to ev.overallDecision,
            "reasons" to ev.reasons,
            "reviewStatus" to rd.status,
            "suggestedClientId" to rd.suggestedClientId,
            "assignedClientId" to rd.assignedClientId
        )
    }
}
