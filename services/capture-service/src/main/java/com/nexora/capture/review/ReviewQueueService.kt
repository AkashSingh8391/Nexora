package com.nexora.capture.review

import com.nexora.capture.ClassificationRecord
import com.nexora.capture.classification.ClassificationCategory
import com.nexora.capture.confidence.ConfidenceRecord
import com.nexora.capture.filing.FilingMethod
import com.nexora.capture.filing.FilingProperties
import com.nexora.capture.filing.FilingService
import com.nexora.capture.matching.ClientRecord
import com.nexora.capture.matching.ClientRecordRepository
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentConfidenceStore
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.capture.store.DocumentPreviewStore
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.capture.store.DocumentReviewQueueStore.QueueRow
import com.nexora.capture.store.DocumentReviewQueueStore.QueuePage
import com.nexora.capture.store.ExtractionResultStore
import com.nexora.shared.tenant.TenantContext
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * The Review Queue operations (§5) — the staff-facing integration points.
 *
 * This is a BACKEND service (no REST controller / no frontend, §9). core-app
 * (or a future controller) calls these under a resolved acting
 * [TenantContext] (tenant + firm) and a caller user id; every method:
 *  1. re-binds [TenantContext] to the caller's (tenant, firm) — the store
 *     and the client repo then fail closed on any cross-tenant/cross-firm
 *     access (§7),
 *  2. validates the reviewer's capability via [ReviewAuthorization]
 *     (read-only ops need a read cap; decide/correct ops need a write cap,
 *     §7 "Validate reviewer permissions before approving or correcting"),
 *  3. persists the decision via [DocumentReviewQueueStore] (guarded state
 *     transitions, idempotent — a re-decide of a decided item is refused,
 *     §7 "idempotent processing"),
 *  4. seals the decision into the shared tamper-evident audit chain
 *     ([ReviewAuditRecorder], §5.9 / §7 "maintain audit history").
 *
 * Nothing here writes to `clients` — [ClientRecordRepository] is read-only;
 * "assigning the correct existing client" only VALIDATES the id exists in
 * the firm, then records it on the queue row (§5.5).
 *
 * Approval → filing hand-off (§10/§12/§13): [approve] is the idempotent
 * approval path. When [filingProps]' `autoFileEnabled` is on, an approved
 * document is placed in the same call (method AUTO); when off, the approval
 * records the PENDING filing intent and placement waits for an explicit
 * trigger/retry. The filing hook NEVER fails the decision: the queue row +
 * audit event are the record; a filing failure is recorded on the filing
 * record and retried (§8 safe retry, no false success).
 */
class ReviewQueueService(
    private val queue: DocumentReviewQueueStore,
    private val confidence: DocumentConfidenceStore,
    private val clients: ClientRecordRepository,
    private val auth: ReviewAuthorization,
    private val audit: ReviewAuditRecorder,
    private val objectMapper: ObjectMapper,
    private val filing: FilingService? = null,
    /** The auto-file switch + filing template (`nexora.capture.filing.*`). */
    private val filingProps: FilingProperties? = null,
    /** Phase 5 read surface — optional so pre-Phase-5 construction sites keep compiling. */
    private val classification: DocumentClassificationStore? = null,
    private val metadata: DocumentMetadataStore? = null,
    private val extraction: ExtractionResultStore? = null,
    private val preview: DocumentPreviewStore? = null
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The queue row + the structured confidence snapshot behind it. */
    data class Detail(
        val queue: QueueRow,
        val confidence: ConfidenceRecord?
    )

    // ── §5.1 Listing pending review documents ────────────────────────────

    /** The firm's open worklist (PENDING + IN_REVIEW by default), oldest
     *  first. Read-capability gated (§7: only authorized staff access
     *  review records). */
    fun pending(tenantId: String, firmId: String, reviewerUserId: String, limit: Int = 100): List<QueueRow> {
        requireReadable(tenantId, firmId, reviewerUserId)
        return withContext(tenantId, firmId) { queue.list(emptySet(), firmId, limit, auth.permittedFiles(reviewerUserId, firmId)?.keys) }
    }

    /** The firm's queue items in specific review states, read-capability gated. */
    fun list(tenantId: String, firmId: String, statuses: Set<ReviewStatus>, reviewerUserId: String, limit: Int = 100): List<QueueRow> {
        requireReadable(tenantId, firmId, reviewerUserId)
        return withContext(tenantId, firmId) { queue.list(statuses, firmId, limit, auth.permittedFiles(reviewerUserId, firmId)?.keys) }
    }

    // ── §5.2 / §5.3 View details + extracted info + classification/matching ─

    /** View a queue item with its classification + matching result. Read-capability gated. */
    fun viewDetail(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): Detail {
        checkDocument(tenantId, firmId, documentId, reviewerUserId)
        val row = withContext(tenantId, firmId) { queue.byDocument(documentId, tenantId, firmId) }
            ?: throw QueueItemNotFoundException(documentId)
        val conf = withContext(tenantId, firmId) { confidence.byDocument(documentId, tenantId, firmId) }
            ?.let { parseRecord(it.resultJson) }
        return Detail(row, conf)
    }

    /**
     * The paged, filterable worklist (Phase 5 §3 "List pending review
     * documents" — with the brief's filters: status / search / document type /
     * category / client / confidence / date range). Read-capability gated;
     * returns the page + the filtered total so the UI can paginate.
     */
    fun listPage(
        tenantId: String, firmId: String, reviewerUserId: String,
        statuses: Set<ReviewStatus> = emptySet(),
        search: String? = null,
        docType: String? = null,
        category: String? = null,
        client: String? = null,
        reason: String? = null,
        minConfidence: Double? = null,
        from: Instant? = null,
        to: Instant? = null,
        page: Int = 0,
        size: Int = 20
    ): QueuePage {
        // Gate FIRST (standalone — [requireReadable] binds + clears its own
        // context), then run the store read in a fresh bound context. Nesting
        // the gate inside the read's withContext would clear the tenant mid-call.
        requireReadable(tenantId, firmId, reviewerUserId)
        return withContext(tenantId, firmId) {
            queue.listPage(statuses, firmId, search, docType, category, client, reason, minConfidence, from, to, page, size, auth.permittedFiles(reviewerUserId, firmId)?.keys)
        }
    }

    /**
     * The firm's live client ids → display names (Phase 5 §4 "Client" column),
     * so the list rows can show NAMES without the frontend ever guessing
     * from ids (§7 "never trust frontend IDs"). One firm-scoped batch read
     * per call — `clientsForFirm` is the repository's existing listing query,
     * RLS-scoped to the acting tenant exactly like the single-[findClient]
     * path.
     */
    fun batchClientNames(tenantId: String, firmId: String, reviewerUserId: String): Map<String, String> {
        requireReadable(tenantId, firmId, reviewerUserId)
        return withContext(tenantId, firmId) {
            val permitted = auth.permittedFiles(reviewerUserId, firmId)?.values?.toSet()
            clients.clientsForFirm(firmId).filter { permitted == null || it.id in permitted }.associate { it.id to it.name }
        }
    }

    /** The queue item exists in this firm (404 otherwise). Read-capability gated. */
    fun requireQueueItem(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): QueueRow {
        checkDocument(tenantId, firmId, documentId, reviewerUserId)
        return withContext(tenantId, firmId) {
            queue.byDocument(documentId, tenantId, firmId) ?: throw QueueItemNotFoundException(documentId)
        }
    }

    /**
     * Original-document info for the review screen (Phase 5 §3 "Retrieve
     * original document info"): the `files` row's preview-relevant fields +
     * the suggested/assigned client names resolved through the firm's
     * client repository. `file` is null when the document is gone from
     * storage scope (deleted / unknown) — the queue row itself is the
     * authoritative snapshot; a missing file row is a UI state, not a fault.
     */
    fun documentInfo(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): Map<String, Any?> {
        val item = requireQueueItem(tenantId, firmId, documentId, reviewerUserId)
        val file = withContext(tenantId, firmId) { preview?.documentInfo(documentId, firmId) }
        val suggestedName = item.suggestedClientId?.let { id ->
            withContext(tenantId, firmId) { clients.findClient(id, firmId)?.name }
        }
        val assignedName = item.assignedClientId?.let { id ->
            withContext(tenantId, firmId) { clients.findClient(id, firmId)?.name }
        }
        return mapOf(
            "documentId" to documentId,
            "originalName" to (file?.originalName ?: item.originalFilename),
            "mimeType" to file?.mimeType,
            "sizeBytes" to file?.sizeBytes,
            "uploadedAt" to file?.uploadedAt?.toString(),
            "clientFileId" to file?.clientFileId,
            "inGeneralInbox" to (file != null && file.clientFileId == null),
            "suggestedClientId" to item.suggestedClientId,
            "suggestedClientName" to suggestedName,
            "assignedClientId" to item.assignedClientId,
            "assignedClientName" to assignedName
        )
    }

    /** The document's latest OCR extraction (Phase 5 §3 "Retrieve extracted OCR text"). */
    fun ocrText(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): Map<String, Any?> {
        requireQueueItem(tenantId, firmId, documentId, reviewerUserId)
        val row = withContext(tenantId, firmId) { extraction?.latestForDocument(documentId) }
            ?: return mapOf("documentId" to documentId, "status" to "PENDING", "combinedText" to null)
        return mapOf(
            "documentId" to documentId,
            "status" to row.status,
            "fileType" to row.fileType,
            "totalPages" to row.totalPages,
            "failedPages" to row.failedPages,
            "fallbackPages" to row.fallbackPages,
            "avgConfidence" to row.avgConfidence,
            "combinedText" to row.combinedText,
            "pagesJson" to row.pagesJson,
            "methodCounts" to row.methodCountsJson,
            "lastError" to row.lastError
        )
    }

    /** The document's extracted metadata + provenance (Phase 5 §3 "Retrieve extracted metadata"). */
    fun extractedMetadata(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): Map<String, Any?> {
        requireQueueItem(tenantId, firmId, documentId, reviewerUserId)
        val row = withContext(tenantId, firmId) { metadata?.byDocument(documentId, tenantId, firmId) }
            ?: return mapOf("documentId" to documentId, "status" to "PENDING")
        return mapOf(
            "documentId" to documentId,
            "status" to row.status.name,
            "errors" to row.errors,
            "metadata" to row.metadata(objectMapper),
            "provenance" to row.provenance(objectMapper),
            "extractedAt" to row.extractedAt?.toString()
        )
    }

    /**
     * The classification + client-matching result WITH ITS ALTERNATIVES
     * (Phase 5 §3 "Retrieve classification result" + "alternative matches"):
     * the persisted [ClassificationRecord] — classification (type/category/
     * confidence/reasons) + matching (status, winner, every viable
     * [com.nexora.capture.matching.ClientMatchResult.candidates candidate],
     * matched fields). Parsed straight from the pipeline's stored JSON, so
     * nothing here re-implements classification/matching — read-only.
     */
    fun classification(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): Map<String, Any?> {
        requireQueueItem(tenantId, firmId, documentId, reviewerUserId)
        val row = withContext(tenantId, firmId) { classification?.byDocument(documentId, tenantId, firmId) }
            ?: return mapOf("documentId" to documentId, "status" to "PENDING")
        val record = parseClassification(row.resultJson)
        return mapOf(
            "documentId" to documentId,
            "documentType" to row.documentType,
            "category" to row.category,
            "classificationStatus" to row.classificationStatus,
            "classificationConfidence" to row.classificationConfidence,
            "matchingStatus" to row.matchingStatus,
            "matchedClientId" to row.matchedClientId,
            "matchingConfidence" to row.matchingConfidence,
            "documentExcerpt" to row.documentExcerpt,
            "errors" to row.errors,
            "processedAt" to row.processedAt?.toString(),
            "classification" to record?.classification,
            "clientMatching" to record?.clientMatching,
            "clientName" to record?.clientName,
            "version" to record?.version
        )
    }

    /**
     * One document's sealed review/filing trail (Phase 5 §3 "Retrieve
     * review history"), newest first — [ReviewAuditRecorder]
     * .documentReviewHistory over the tamper-evident chain.
     */
    fun documentReviewHistory(tenantId: String, firmId: String, documentId: String, reviewerUserId: String, limit: Int = 100): List<Map<String, Any?>> {
        // The item must EXIST in this firm's queue — like every other
        // document-scoped read endpoint — so an unknown document is a 404,
        // not an empty-but-200 trail (a document with no queue item has no
        // sealed review events; the audit trail is queue-scoped).
        requireQueueItem(tenantId, firmId, documentId, reviewerUserId)
        return withContext(tenantId, firmId) {
            audit.documentReviewHistory(documentId, firmId, limit)
        }
    }

    /**
     * The document's ORIGINAL BYTES for the inline preview (Phase 5 §5-A).
     * Queue-scoped like the other per-document reads: the item must EXIST in
     * this firm's queue (404 otherwise), then the bytes come from the
     * firm-scoped `files` row + storage.
     */
    fun previewDocument(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): Pair<com.nexora.capture.store.DocumentPreviewStore.FileRow, ByteArray> {
        requireQueueItem(tenantId, firmId, documentId, reviewerUserId)
        return withContext(tenantId, firmId) {
            requireNotNull(preview) { "preview store is not wired on this deployment" }
                .previewBytes(documentId, firmId)
        }
    }

    private fun parseClassification(json: String): ClassificationRecord? =
        try { objectMapper.readValue(json, ClassificationRecord::class.java) } catch (_: Exception) { null }

    // ── §5.4 / §5.5 / §5.6 / §5.7 Record a decision (approve / reject /
    //    correct client / correct classification) ─────────────────────────

    /**
     * A reviewer's final decision. [decision] is APPROVED / CORRECTED /
     * REJECTED. Corrections are recorded when the reviewer overrides the
     * pipeline's suggestion:
     *  - [assignedClientId]        — §5.5 "assigning the correct existing client"
     *  - [assignedDocumentType] / [assignedCategory] — §5.6 "correcting category and type"
     *
     * A decision of CORRECTED requires at least one correction to be
     * present (a corrected client OR a corrected classification) — approving
     * "as corrected" with nothing corrected is contradictory. An
     * [assignedClientId], when provided, must be a live client of this firm
     * (firm-scoped validation — an invalid / cross-firm id is rejected, §8).
     *
     * Write-capability gated. Seals the decision into the audit chain.
     */
    fun decide(
        tenantId: String, firmId: String, documentId: String,
        decision: ReviewStatus, reviewerUserId: String,
        assignedClientId: String? = null,
        assignedDocumentType: String? = null,
        assignedCategory: String? = null,
        notes: String? = null
    ): QueueRow {
        checkDocument(tenantId, firmId, documentId, reviewerUserId, write = true)
        require(decision.isDecided) { "decide() requires a decided status (APPROVED/CORRECTED/REJECTED), got $decision" }

        // §5.6: a corrected classification must use a known document type
        // / PRD category (not an invented one — §6 of the classification task).
        if (assignedDocumentType != null) {
            require(com.nexora.capture.classification.DocumentType.fromName(assignedDocumentType) != null) {
                "assignedDocumentType '$assignedDocumentType' is not a known document type"
            }
        }
        val knownCategory: com.nexora.capture.classification.ClassificationCategory? = assignedCategory?.let { raw ->
            val known = runCatching {
                com.nexora.capture.classification.ClassificationCategory.valueOf(raw)
            }.getOrNull()
            require(known != null) {
                "assignedCategory '$raw' is not one of the 9 PRD categories"
            }
            known
        }
        // PRD v7 §8.2: when BOTH correction fields are supplied they must form
        // a COMPATIBLE pair — the type's canonical taxonomy category
        // (`DocumentType.category`) must equal the assigned category. The
        // pipeline derives category FROM type, so any pair it recorded is
        // compatible; only a human-picked mismatch can fail here. A type-
        // only or category-only correction is validated on its own value
        // above (the other field staying null means no pair to check) and
        // filing's destination logic keeps tolerating pre-existing mismatches.
        val knownType: com.nexora.capture.classification.DocumentType? =
            assignedDocumentType?.let { com.nexora.capture.classification.DocumentType.fromName(it)!! }
        if (knownType != null && knownCategory != null && knownType.category != knownCategory) {
            val valid = com.nexora.capture.classification.DocumentType.values()
                .filter { it.category == knownCategory }
                .joinToString { it.name }
            throw IllegalArgumentException(
                "document type '$assignedDocumentType' belongs to category ${knownType.category.name}, not " +
                    "'$assignedCategory' — valid types for '$assignedCategory': $valid"
            )
        }

        // §5.5: a client assignment must resolve to a LIVE client in this
        // firm (fail-closed on a cross-firm / unknown / deleted id).
        val assignedClient = assignedClientId?.let {
            withContext(tenantId, firmId) {
                val permitted = auth.permittedFiles(reviewerUserId, firmId, write = true)
                if (permitted != null && it !in permitted.values) null else clients.findClient(it, firmId)
            }
                ?: throw InvalidClientAssignmentException(
                    "assigned client '$assignedClientId' is not a live client of this firm"
                )
        }

        val corrected = decision == ReviewStatus.CORRECTED
        if (corrected) {
            require(assignedClient != null || assignedDocumentType != null || assignedCategory != null) {
                "a CORRECTED decision must carry a correction (client and/or classification)"
            }
        }

        val row = withContext(tenantId, firmId) {
            queue.recordDecision(
                documentId = documentId, tenantId = tenantId, firmId = firmId,
                decision = decision, reviewerUserId = reviewerUserId,
                assignedClientId = assignedClientId,
                assignedDocumentType = assignedDocumentType,
                assignedCategory = assignedCategory,
                reviewNotes = notes
            )
        }

        // The decision seals into the shared audit chain WHILE the acting
        // tenant context is bound (the recorder reads tenantId/firmId from it,
        // so the INSERT lands on the right tenant/firm columns).
        withContext(tenantId, firmId) {
            audit.record(
                action = when (decision) {
                    ReviewStatus.APPROVED -> ReviewAuditRecorder.Actions.REVIEW_APPROVED
                    ReviewStatus.CORRECTED -> ReviewAuditRecorder.Actions.REVIEW_CORRECTED
                    else -> ReviewAuditRecorder.Actions.REVIEW_REJECTED
                },
                resourceType = "document_review",
                details = mapOf(
                    "documentId" to documentId,
                    "firmId" to firmId,
                    "decision" to decision.name,
                    "assignedClientId" to assignedClientId,
                    "assignedDocumentType" to assignedDocumentType,
                    "assignedCategory" to assignedCategory,
                    "assignedClientName" to assignedClient?.name,
                    "notes" to notes
                ),
                actorUserId = reviewerUserId,
                resourceId = documentId
            )
            // §11 "client reassignment" — a CORRECTED decision that points the
            // document at a DIFFERENT client than the pipeline suggested is a
            // reassignment and gets its own audit event (the decision event
            // above carries the outcome; this one is the reassignment record).
            if (decision == ReviewStatus.CORRECTED &&
                assignedClientId != null &&
                row.suggestedClientId != null &&
                assignedClientId != row.suggestedClientId
            ) {
                audit.record(
                    action = ReviewAuditRecorder.Actions.CLIENT_REASSIGNED,
                    resourceType = "document_review",
                    details = mapOf(
                        "documentId" to documentId,
                        "firmId" to firmId,
                        "from" to row.suggestedClientId,
                        "to" to assignedClientId,
                        "toClientName" to assignedClient?.name,
                        "reason" to notes
                    ),
                    actorUserId = reviewerUserId,
                    resourceId = documentId
                )
            }
        }

        if (decision == ReviewStatus.APPROVED || decision == ReviewStatus.CORRECTED) {
            filingHandOff(row, decision, reviewerUserId)
        }
        return row
    }

    // ── H4 Bulk assignment ────────────────────────────────────────────────

    /**
     * Bulk review-queue assignment (§4 of the Week-4 task): assign a client
     * and/or category to SEVERAL queue items in one call, with SAFE
     * partial-failure semantics —
     *
     *  - each document is decided through the SAME per-document [decide]
     *    path (permissions, tenant/firm scoping, client + category
     *    validation, audit sealing, filing hand-off for CORRECTED items),
     *    so a bulk call cannot bypass any business rule the single-doc
     *    path enforces;
     *  - a per-document failure (item not open, unknown client, bad
     *    category, …) does NOT roll back the others — each failure is
     *    captured with its reason and the loop continues (the request
     *    reports both successes and failures);
     *  - the acting reviewer's write capability + firm scope are checked
     *    ONCE up front (a reviewer without decide rights is rejected before
     *    any item is touched — fail-closed, not N silent no-ops);
     *  - each bulk decision is audited as a normal decision event
     *    ([decide] seals it) PLUS one bulk-assignment event per request,
     *    so the trail shows both the batch and every per-document outcome.
     */
    fun bulkAssign(
        tenantId: String, firmId: String, reviewerUserId: String,
        /** documentId → the correction fields for that item. */
        assignments: Map<String, BulkAssignment>,
        notes: String? = null
    ): List<BulkAssignmentOutcome> {
        // Capability ONCE: a reviewer without decide rights cannot bulk-
        // assign anything (no per-document capability re-checks needed — the
        // gate is user-scoped, not document-scoped).
        requireDecider(tenantId, firmId, reviewerUserId)

        val results = assignments.map { (documentId, a) ->
            try {
                decide(
                    tenantId = tenantId, firmId = firmId, documentId = documentId,
                    decision = a.decision ?: ReviewStatus.CORRECTED,
                    reviewerUserId = reviewerUserId,
                    assignedClientId = a.assignedClientId,
                    assignedDocumentType = a.assignedDocumentType,
                    assignedCategory = a.assignedCategory,
                    notes = notes
                )
                BulkAssignmentOutcome(
                    documentId = documentId, success = true,
                    status = "DECIDED", error = null
                )
            } catch (e: Exception) {
                // Per-document failure isolation: capture + continue. The
                // decision is NOT half-applied (decide is single-transaction
                // per item: recordDecision + audit are one unit; a failure
                // here means this item stays open).
                BulkAssignmentOutcome(
                    documentId = documentId, success = false,
                    status = "FAILED", error = e.message
                )
            }
        }

        // One audit event for the BULK request (the per-document decision
        // events are already sealed by decide; this is the batch record).
        withContext(tenantId, firmId) {
            audit.record(
                action = ReviewAuditRecorder.Actions.BULK_ASSIGNED,
                resourceType = "document_review",
                details = mapOf(
                    "firmId" to firmId,
                    "documentCount" to assignments.size,
                    "succeeded" to results.count { it.success },
                    "failed" to results.count { !it.success },
                    "documentIds" to assignments.keys.toList(),
                    "notes" to notes
                ),
                actorUserId = reviewerUserId,
                resourceId = null
            )
        }
        return results
    }

    /** One item's fields in a bulk assignment. `decision` defaults to
     *  CORRECTED (a bulk "assignment" of client/category is, by definition,
     *  a correction — APPROVED is the no-correction path, use /approve). */
    data class BulkAssignment(
        val assignedClientId: String? = null,
        val assignedDocumentType: String? = null,
        val assignedCategory: String? = null,
        val decision: ReviewStatus? = null
    )

    /** One item's outcome — success + resulting status, or the failure
     *  reason (never a thrown exception; the loop continues on errors). */
    data class BulkAssignmentOutcome(
        val documentId: String,
        val success: Boolean,
        val status: String,
        val error: String?
    )

    // ── §10 Approval (idempotent) + the auto-filing hand-off ──────────────

    /**
     * The idempotent approval (§3 "idempotent approvals").
     *  - open item  → record APPROVED, seal the audit event, then run the
     *                 filing hand-off ([filingIntentOrFile]);
     *  - already APPROVED → NO-OP success: return the row and re-run the
     *                 filing hand-off (a repeated approval trigger must not
     *                 create duplicate records; [FilingService] is
     *                 idempotent on a FILIED record, §7);
     *  - REJECTED / CORRECTED → refuse with a state error (a decision is
     *                 final; changing it is the CORRECTED path, not a
     *                 re-approval, §3 "keep review-queue statuses separate").
     *
     * @return the decided queue row.
     */
    fun approve(
        tenantId: String, firmId: String, documentId: String, reviewerUserId: String
    ): QueueRow {
        checkDocument(tenantId, firmId, documentId, reviewerUserId, write = true)
        val current = withContext(tenantId, firmId) { queue.byDocument(documentId, tenantId, firmId) }
            ?: throw QueueItemNotFoundException(documentId)

        return when (current.status) {
            ReviewStatus.APPROVED -> {
                // Idempotent: the decision is final; only the filing hand-off
                // runs again (a no-op when already FILIED). No second audit
                // event for a decision that already happened (§7 idempotency).
                filingHandOff(current, ReviewStatus.APPROVED, reviewerUserId)
                current
            }
            ReviewStatus.PENDING, ReviewStatus.IN_REVIEW -> {
                val row = withContext(tenantId, firmId) {
                    queue.recordDecision(
                        documentId = documentId, tenantId = tenantId, firmId = firmId,
                        decision = ReviewStatus.APPROVED, reviewerUserId = reviewerUserId,
                        assignedClientId = null, assignedDocumentType = null,
                        assignedCategory = null, reviewNotes = null
                    )
                }
                withContext(tenantId, firmId) {
                    audit.record(
                        action = ReviewAuditRecorder.Actions.REVIEW_APPROVED,
                        resourceType = "document_review",
                        details = mapOf(
                            "documentId" to documentId, "firmId" to firmId,
                            "decision" to ReviewStatus.APPROVED.name, "notes" to null
                        ),
                        actorUserId = reviewerUserId,
                        resourceId = documentId
                    )
                }
                filingHandOff(row, ReviewStatus.APPROVED, reviewerUserId)
                row
            }
            else -> throw com.nexora.capture.store.InvalidReviewStateException(
                "cannot approve: item is already ${current.status.name} (a decision is final)"
            )
        }
    }

    /**
     * The approval → filing hand-off. Persist the review decision first, then
     * run the filing path selected by [filingProps]' `autoFileEnabled`:
     * ON → place the document now (method AUTO; CORRECTED files as
     * STAFF_ASSISTED — its metadata was human-adjusted); OFF → record the
     * PENDING filing intent and wait for an explicit trigger/retry. Failing
     * either never undoes the decision (recorded on the filing record, §8).
     */
    private fun filingHandOff(row: QueueRow, decision: ReviewStatus, reviewerUserId: String) {
        val filingSvc = filing ?: return // filing not wired (pre-V6 deployments / tests)
        val tenantId = row.tenantId
        val firmId = row.firmId
        try {
            if (filingProps?.autoFileEnabled == true) {
                val method = if (decision == ReviewStatus.CORRECTED) FilingMethod.STAFF_ASSISTED
                else FilingMethod.AUTO
                withContext(tenantId, firmId) {
                    filingSvc.file(tenantId, firmId, row.documentId, method, reviewerUserId)
                }
            } else {
                // Record the PENDING intent so the destination is durable;
                // the placement waits for an explicit trigger/retry.
                withContext(tenantId, firmId) {
                    filingSvc.recordApprovalIntent(
                        tenantId, firmId, row.documentId,
                        clientId = row.assignedClientId ?: row.suggestedClientId, clientFileId = null,
                        documentType = row.assignedDocumentType,
                        category = row.assignedCategory,
                        financialYear = null,
                        originalFilename = row.originalFilename,
                        originalStorageKey = null,
                        approvedBy = reviewerUserId
                    )
                }
            }
        } catch (e: Exception) {
            // No false success: the decision stands; the filing record
            // carries the failure for a safe retry (§8 "record the reason;
            // safe retry; diagnostic logs").
            log.warn(
                "filing hand-off for document {} (decision {}) failed — recorded for retry: {}",
                row.documentId, decision.name, e.message, e
            )
        }
    }

    // ── §5.4 Claim an open item (PENDING → IN_REVIEW) ────────────────────

    /** A reviewer claims a PENDING item to review (IN_REVIEW). Write-capability gated. */
    fun claim(tenantId: String, firmId: String, documentId: String, reviewerUserId: String): QueueRow {
        checkDocument(tenantId, firmId, documentId, reviewerUserId, write = true)
        val row = withContext(tenantId, firmId) {
            queue.claim(documentId, tenantId, firmId, reviewerUserId)
        }
        withContext(tenantId, firmId) {
            audit.record(
                action = ReviewAuditRecorder.Actions.REVIEW_CLAIMED,
                resourceType = "document_review",
                details = mapOf("documentId" to documentId, "firmId" to firmId),
                actorUserId = reviewerUserId,
                resourceId = documentId
            )
        }
        return row
    }

    // ── §5.9 / §7 Audit history of review decisions ──────────────────────

    /** The firm's review-decision history from the shared audit chain. */
    fun reviewHistory(tenantId: String, firmId: String, limit: Int = 100): List<Map<String, Any?>> =
        withContext(tenantId, firmId) { audit.reviewHistory(firmId, limit) }

    // ── capability gates ──────────────────────────────────────────────────

    fun checkDocument(tenant: String, firm: String, doc: String, user: String, write: Boolean = false) {
        if (write) requireDecider(tenant, firm, user) else requireReadable(tenant, firm, user)
        // Object-tier gate: a General Inbox document (files row present,
        // client_file_id IS NULL) has no client file to grant on — its
        // boundary is the capability check above + firm ownership, the same
        // inbox model core-app's tray enforces, so it is addressable by every
        // review-capable staff member of the firm. A client-file document (or
        // a document whose files row is missing, fail-closed) still passes
        // through the reviewer's granted client files.
        val file = withContext(tenant, firm) { preview?.documentInfo(doc, firm) }
        val provenInbox = file != null && file.clientFileId == null
        if (!provenInbox &&
            withContext(tenant, firm) { auth.permittedFiles(user, firm, doc, write)?.isEmpty() == true })
            throw QueueItemNotFoundException(doc)
    }

    private fun requireReadable(tenantId: String, firmId: String, userId: String) {
        val ok = withContext(tenantId, firmId) { auth.canRead(userId, firmId) }
        if (!ok) {
            // The denial is sealed into the audit chain while the context is
            // still bound (a "who tried what, and was refused" record, §7).
            withContext(tenantId, firmId) {
                audit.record(
                    action = ReviewAuditRecorder.Actions.REVIEW_DENIED,
                    resourceType = "permission",
                    details = mapOf("op" to "read", "userId" to userId, "firmId" to firmId),
                    actorUserId = userId,
                    resourceId = null
                )
            }
            throw UnauthorizedReviewerException(userId)
        }
    }

    private fun requireDecider(tenantId: String, firmId: String, userId: String) {
        val ok = withContext(tenantId, firmId) { auth.canDecide(userId, firmId) }
        if (!ok) {
            withContext(tenantId, firmId) {
                audit.record(
                    action = ReviewAuditRecorder.Actions.REVIEW_DENIED,
                    resourceType = "permission",
                    details = mapOf("op" to "decide", "userId" to userId, "firmId" to firmId),
                    actorUserId = userId,
                    resourceId = null
                )
            }
            throw UnauthorizedReviewerException(userId)
        }
    }

    /** Bind the acting tenant context for the scoped store/repo/audit calls. */
    private inline fun <T> withContext(tenantId: String, firmId: String, block: () -> T): T {
        TenantContext.set(tenantId, firmId)
        return try { block() } finally { TenantContext.clear() }
    }

    private fun parseRecord(json: String): ConfidenceRecord? =
        try { objectMapper.readValue(json, ConfidenceRecord::class.java) } catch (_: Exception) { null }
}

/** The queue item was not found in this (tenant, firm). */
class QueueItemNotFoundException(documentId: String) :
    NoSuchElementException("no review-queue item for document $documentId in the acting firm")

/** The reviewer lacks the required capability for the operation. */
class UnauthorizedReviewerException(userId: String) :
    SecurityException("user $userId lacks the capability for this review operation")

/** A client assignment that does not resolve to a live client of the firm. */
class InvalidClientAssignmentException(message: String) : IllegalArgumentException(message)
