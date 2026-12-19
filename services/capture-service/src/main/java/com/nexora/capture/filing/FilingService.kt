package com.nexora.capture.filing

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.correction.CorrectionService
import com.nexora.capture.classification.DocumentType
import com.nexora.capture.filing.FilingStore.FilingRow
import com.nexora.capture.review.ReviewAuditRecorder
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.shared.tenant.TenantContext

/**
 * Automatic + staff-assisted Filing (§4 / §12 / §13): place an approved
 * document into the correct Client File → financial-year folder → category
 * subfolder, record the final placement, and seal the audit trail.
 *
 * Reuse, not duplication (§14): the Client File + folder tree are core-app's
 * `tenant_common.client_files` / `folders` — reached through [FilingContextStore]
 * (DB-level, same shared Postgres + RLS as every other capture store), never
 * re-implemented. The destination is derived from the APPROVED review-queue
 * row (client + type + category) and the effective financial year (a
 * correction always wins over the extracted value, via [CorrectionService]).
 *
 * Fail-closed (§8 / §12): no client or write grant means no placement. For
 * an explicit staff assignment, the confirmed client remains the destination
 * when year/category metadata is incomplete: the document moves to that
 * Client File root and remains in EXCEPTION until template filing can finish.
 * No client/year/category is guessed; every incomplete or failed attempt is
 * recorded and safely retryable.
 */
class FilingService(
    private val queue: DocumentReviewQueueStore,
    private val filing: FilingStore,
    private val context: FilingContextStore,
    private val corrections: CorrectionService,
    private val classification: DocumentClassificationStore,
    private val confidenceStore: com.nexora.capture.store.DocumentConfidenceStore,
    private val metadataStore: com.nexora.capture.store.DocumentMetadataStore,
    private val props: FilingProperties,
    private val audit: ReviewAuditRecorder,
    private val auth: com.nexora.capture.review.ReviewAuthorization,
    private val objectMapper: ObjectMapper
) {
    /** The outcome of a filing attempt (returned to the caller; never thrown for a domain failure). */
    data class FilingOutcome(
        val documentId: String,
        val status: FilingStatus,
        val finalFolderId: String?,
        val finalFolderPath: String?,
        val financialYear: String?,
        val method: FilingMethod,
        val reason: String?
    )

    /**
     * Trigger (or retry) the filing of an approved document.
     *
     *  1. read the APPROVED/CORRECTED review-queue row (an unresolved client
     *     — APPROVED with no assigned client — is refused, §3 "no filing
     *     with unresolved client"; a REJECTED / non-open item is refused).
     *  2. resolve tenant/firm/assigned client → dedicated client file.
     *  3. resolve the effective financial year (correction > extraction).
     *  4. find-or-create the year folder + category subfolder (template).
     *  5. move the document row's `folder_id` to the destination.
     *  6. record the filing row + provenance + method, seal the audit chain.
     *
     * Idempotent (§7): a FILIED document returns its record without re-moving;
     * a FAILED / EXCEPTION record is retried (attempts++). A grant check runs
     * for every explicit (staff-assisted / manual-retry) trigger; an AUTO
     * trigger runs under the service's own context (the service role already
     * has the DML grants — there is no human actor to gate).
     *
     * @param actorUserId the acting user for a STAFF_ASSISTED / MANUAL_RETRY
     *   trigger (used for the grant check + provenance). `null` for AUTO.
     */
    fun file(
        tenantId: String, firmId: String, documentId: String,
        method: FilingMethod = FilingMethod.STAFF_ASSISTED,
        actorUserId: String? = null
    ): FilingOutcome = withContext(tenantId, firmId) {
        val existing = filing.byDocument(documentId, tenantId, firmId)

        // Idempotent: already placed → return the record, no re-move (§7).
        if (existing?.status == FilingStatus.FILIED) {
            return@withContext FilingOutcome(
                documentId, FilingStatus.FILIED,
                existing.finalFolderId, existing.finalFolderPath,
                existing.financialYear, existing.method ?: method, "already filed (no-op)"
            )
        }

        // The approved decision is the filing's INPUT (and its provenance).
        val q = queue.byDocument(documentId, tenantId, firmId)
            ?: throw FilingSourceException("no review-queue item for document $documentId")
        if (q.status != com.nexora.capture.review.ReviewStatus.APPROVED &&
            q.status != com.nexora.capture.review.ReviewStatus.CORRECTED) {
            throw FilingSourceException(
                "document $documentId is ${q.status.name}, not APPROVED/CORRECTED — " +
                    "rejection / unresolved items do not enter automatic filing (§3)"
            )
        }

        // §3 "no filing with an unresolved client": the client is the
        // CORRECTED assignment when a reviewer set one (a CORRECTED decision
        // wins), else the pipeline's suggested client — a reviewer APPROVING
        // the suggestion is the human confirmation of that match. Neither
        // present → the client is unresolved and the document does NOT file.
        val clientId = q.assignedClientId ?: q.suggestedClientId
            ?: return@withContext beginFail(
                documentId, tenantId, firmId, method, actorUserId, q,
                null, FilingStatus.FAILED,
                "document $documentId has no resolved client (no assignment, no confirmed suggestion) — " +
                    "filing requires a resolved client (§3)"
            )

        val clientFileId = context.dedicatedClientFileId(clientId, tenantId, firmId)
            ?: return@withContext beginFail(
                documentId, tenantId, firmId, method, actorUserId, q,
                null, FilingStatus.EXCEPTION,
                "no dedicated client file for client $clientId — destination undeterminable " +
                    "returned to exception (§12: do not guess)"
            )

        // §9 two-tier model (core-app's §405/§406): a caller whose role holds
        // "*" (FIRM_ADMIN, ACTIVE) bypasses the object tier, exactly as
        // ClientFileService does. Everyone else must hold a live WRITE grant
        // on the destination client file. AUTO has no human actor — the
        // service role already holds the DML grants; the approval decision
        // upstream is the authorization for it.
        if (actorUserId != null &&
            !auth.bypassesObjectGrants(actorUserId, firmId) &&
            !context.hasWriteGrant(actorUserId, clientFileId, tenantId, firmId)) {
            return@withContext beginFail(
                documentId, tenantId, firmId, method, actorUserId, q,
                clientFileId, FilingStatus.FAILED,
                "no write grant on client file $clientFileId for user $actorUserId (§9)"
            )
        }

        // Effective financial year: a staff correction overrides the value the
        // extractor saw (§2.B "store corrections separately" — the pipeline
        // reads the latest correction, else the extracted value).
        val effectiveYear = corrections.effectiveValue(tenantId, firmId, documentId, "financialYear")
        val financialYear = effectiveYear ?: q.metadataJson.let { extractFinancialYear(it) }
        // The destination type/category: the corrected (assigned) values win,
        // else the classification row's, else the queue snapshot's (the
        // pipeline's own classification recorded at enqueue — not a guess).
        val clsRow = classification.byDocument(documentId, tenantId, firmId)
        val docType = q.assignedDocumentType ?: clsRow?.documentType ?: q.documentType
        val correctedTypeCategory = q.assignedDocumentType?.let(DocumentType::fromName)?.category?.name
        val categoryKey = q.assignedCategory ?: correctedTypeCategory ?: clsRow?.category ?: q.category
        val categoryFolderName = props.categoryFolders[categoryKey]
            ?: FilingProperties.DEFAULT_CATEGORY_FOLDERS[categoryKey]
        if (categoryKey == null || categoryFolderName == null) {
            return@withContext placeAtClientRoot(
                documentId, tenantId, firmId, method, actorUserId, q, clientFileId,
                "no category / type determinable; placed in the assigned Client File root " +
                    "until classification is corrected"
            )
        }
        val supportedType = DocumentType.fromName(docType)
        if (docType != null && (supportedType == null ||
                (supportedType.category.name != categoryKey && q.assignedCategory == null))) {
            return@withContext placeAtClientRoot(
                documentId, tenantId, firmId, method, actorUserId, q, clientFileId,
                "document type '$docType' is unsupported or does not belong to category '$categoryKey'"
            )
        }

        // Record the intent (destination fields + PENDING) BEFORE entering the
        // attempt — a direct trigger without a prior approval-intent still
        // yields a single record, not a second one (§7 no duplicates).
        val provenance = context.documentProvenance(documentId, tenantId, firmId)
        filing.upsertPending(
            documentId = documentId, tenantId = tenantId, firmId = firmId,
            clientId = clientId, clientFileId = clientFileId,
            documentType = docType, category = categoryKey,
            financialYear = financialYear,
            originalFilename = q.originalFilename,
            originalStorageKey = provenance.second,
            approvedBy = q.reviewerUserId
        )

        // Enter the attempt (PENDING/FAILED/EXCEPTION → FILING).
        filing.beginFiling(documentId, tenantId, firmId)

        // One resolver is shared with the automatic lane. A missing FY omits
        // only that path segment; it never guesses a year or loses taxonomy.
        val destination = resolveDestination(
            clientFileId, tenantId, firmId, financialYear, categoryFolderName, supportedType
        )
        val categoryFolderId = destination.folderId
        val finalPath = destination.path

        // Move both associations: folders are scoped to a client file, while
        // the Files list's Client column is read from client_file_id. The
        // original storage object is untouched (§6).
        val moved = context.moveDocumentToFolder(
            documentId, tenantId, firmId, clientFileId, categoryFolderId
        )
        if (moved == 0) {
            return@withContext beginFail(
                documentId, tenantId, firmId, method, actorUserId, q,
                clientFileId, FilingStatus.FAILED,
                "document $documentId not found / not owned by this firm for placement (§8)"
            )
        }

        if (financialYear.isNullOrBlank() || supportedType == null) {
            val reason = buildList {
                if (financialYear.isNullOrBlank()) add("financial year is unavailable; placed under the client category/type folders without a tax-year folder")
                if (supportedType == null) add("document type is unclassified; placed in the category fallback folder")
            }.joinToString("; ")
            filing.markFailed(
                documentId, tenantId, firmId, FilingStatus.EXCEPTION, reason, method,
                categoryFolderId, finalPath
            )
            audit.record(
                action = ReviewAuditRecorder.Actions.FILING_EXCEPTION,
                resourceType = "document_filing",
                details = mapOf(
                    "documentId" to documentId, "clientId" to clientId, "clientFileId" to clientFileId,
                    "finalFolderId" to categoryFolderId, "finalFolderPath" to finalPath,
                    "financialYear" to financialYear, "category" to categoryKey,
                    "documentType" to docType, "status" to FilingStatus.EXCEPTION.name,
                    "reason" to reason, "method" to method.name
                ),
                actorUserId = actorUserId ?: q.reviewerUserId,
                resourceId = documentId
            )
            return@withContext FilingOutcome(
                documentId, FilingStatus.EXCEPTION, categoryFolderId, finalPath, financialYear, method, reason
            )
        }

        // Land the attempt: FILING → FILIED + seal the audit chain.
        filing.markFilled(
            documentId = documentId, tenantId = tenantId, firmId = firmId,
            finalFolderId = categoryFolderId, finalFolderPath = finalPath,
            method = method, filedBy = actorUserId ?: q.reviewerUserId
        )

        audit.record(
            action = if (method == FilingMethod.MANUAL_RETRY) ReviewAuditRecorder.Actions.FILING_RETRY
            else ReviewAuditRecorder.Actions.FILING_COMPLETED,
            resourceType = "document_filing",
            details = mapOf(
                "documentId" to documentId, "firmId" to firmId,
                "clientId" to clientId, "clientFileId" to clientFileId,
                "finalFolderId" to categoryFolderId, "finalFolderPath" to finalPath,
                "financialYear" to financialYear, "category" to categoryKey,
                "method" to method.name, "filedBy" to (actorUserId ?: "auto")
            ),
            actorUserId = actorUserId ?: q.reviewerUserId,
            resourceId = documentId
        )

        FilingOutcome(
            documentId, FilingStatus.FILIED,
            categoryFolderId, finalPath, financialYear, method, null
        )
    }

    /**
     * Auto-file a HIGH-CONFIDENCE document that skipped the review queue
     * (the §7 lane "high-confidence items file automatically": the confidence
     * stage's [com.nexora.capture.confidence.ProcessingDecision.AUTO_PROCESS]
     * means every gate passed — matching ≥ auto floor, classification ≥
     * auto floor, OCR quality, metadata completeness, no conflicts).
     *
     * Unlike [file] there is NO review-queue row: the authoritative inputs
     * are the pipeline's OWN stored rows —
     *  - `document_classification` (matched client + document type + category
     *    + confidence — the decision that gated AUTO_PROCESS),
     *  - `document_confidence` (the AUTO_PROCESS decision itself; a missing
     *    row means the document is not auto-processed and refuses),
     *  - the extracted metadata (financial year; a correction still wins).
     *
     * The gates are exactly [file]'s, minus the human-decision inputs:
     *  - no matched client → FAILED (never a guess, §13 "never randomly
     *    select a client");
     *  - no dedicated client file → EXCEPTION;
     *  - undeterminable category → the document is still moved into the
     *    matched client's FILE ROOT and recorded EXCEPTION;
     *  - undeterminable year with a known category/type → the safe
     *    category/type hierarchy is used without guessing a year, and the
     *    filing stays EXCEPTION until a correction lets a retry add FY;
     *  - document not owned by the firm (move affects 0 rows) → FAILED.
     *
     * Idempotent + safe-retry like [file] (§7): FILIED is a no-op; a
     * FAILED/EXCEPTION record is re-attempted (attempts++). The intent is
     * recorded BEFORE the attempt (one PENDING record per document, §7) and
     * the audit chain is sealed with method AUTO + the same reason
     * vocabulary as the queue lane. No human actor — the service context
     * holds the DML grants; the upstream gate passage IS the authorization.
     */
    fun fileAutoProcessed(
        tenantId: String, firmId: String, documentId: String,
        method: FilingMethod = FilingMethod.AUTO
    ): FilingOutcome = withContext(tenantId, firmId) {
        val existing = filing.byDocument(documentId, tenantId, firmId)

        // Idempotent: already placed → return the record, no re-move (§7).
        if (existing?.status == FilingStatus.FILIED) {
            return@withContext FilingOutcome(
                documentId, FilingStatus.FILIED,
                existing.finalFolderId, existing.finalFolderPath,
                existing.financialYear, existing.method ?: method, "already filed (no-op)"
            )
        }

        // The AUTO-PROCESS decision is the filing's INPUT (and its provenance
        // — a document that is not auto-processed must not take this lane).
        val confRow = confidenceStore.byDocument(documentId, tenantId, firmId)
        if (confRow?.decision != "AUTO_PROCESS") {
            throw FilingSourceException(
                "document $documentId has no AUTO_PROCESS confidence decision " +
                    "(decision: ${confRow?.decision ?: "ABSENT"}) — the auto-file lane is for " +
                    "high-confidence documents only; everything else goes through the review queue"
            )
        }

        // The pipeline's own classification result — the stored match decision.
        val clsRow = classification.byDocument(documentId, tenantId, firmId)
        val clientId = clsRow?.matchedClientId
            ?: return@withContext autoFail(
                documentId, tenantId, firmId, method,
                null, null, FilingStatus.FAILED,
                "document $documentId has no matched client on its classification row — " +
                    "filing requires a resolved client (§13: never a guess)"
            )

        val clientFileId = context.dedicatedClientFileId(clientId, tenantId, firmId)
            ?: return@withContext autoFail(
                documentId, tenantId, firmId, method,
                clientId, null, FilingStatus.EXCEPTION,
                "no dedicated client file for client $clientId — destination undeterminable " +
                    "returned to exception (§12: do not guess)"
            )

        // Effective financial year: a correction always wins over the
        // extracted value (§2.B), else the extraction's.
        val effectiveYear = corrections.effectiveValue(tenantId, firmId, documentId, "financialYear")
        val metadataJson = metadataStore.byDocument(documentId, tenantId, firmId)?.metadataJson ?: "{}"
        val financialYear = effectiveYear ?: metadataJson.let { extractFinancialYear(it) }

        // The destination category: the classification row's own. Under the
        // match-dominant auto-file rule an AUTO-processed document may reach
        // this lane with an UNCLASSIFIED type / thin metadata — the client
        // decision still stands; only the placement depth is affected.
        val docType = clsRow?.documentType
        val categoryKey = clsRow?.category ?: docType?.let(DocumentType::fromName)?.category?.name
        val categoryFolderName = props.categoryFolders[categoryKey]
            ?: FilingProperties.DEFAULT_CATEGORY_FOLDERS[categoryKey]

        // A missing category has no safe taxonomy destination, so retain the
        // existing match-dominant client-root exception. Missing FY alone is
        // handled by the shared resolver and preserves category/type folders.
        if (categoryKey == null || categoryFolderName == null) {
            return@withContext autoPlaceAtClientRoot(
                documentId, tenantId, firmId, method, clientId, clientFileId, docType, categoryKey,
                financialYear,
                "no category / type for document $documentId (classification undeterminable)"
            )
        }
        val supportedType = DocumentType.fromName(docType)
        if (docType != null && (supportedType == null || supportedType.category.name != categoryKey)) {
            return@withContext autoPlaceAtClientRoot(
                documentId, tenantId, firmId, method, clientId, clientFileId, docType, categoryKey,
                financialYear, "document type '$docType' is unsupported or does not belong to category '$categoryKey'"
            )
        }

        // Record the intent (destination fields + PENDING) BEFORE entering
        // the attempt — one PENDING record per document, never a second
        // (§7 no duplicates).
        val provenance = context.documentProvenance(documentId, tenantId, firmId)
        filing.upsertPending(
            documentId = documentId, tenantId = tenantId, firmId = firmId,
            clientId = clientId, clientFileId = clientFileId,
            documentType = docType, category = categoryKey,
            financialYear = financialYear,
            originalFilename = provenance.first,
            originalStorageKey = provenance.second,
            approvedBy = null
        )

        // Enter the attempt (PENDING/FAILED/EXCEPTION → FILING).
        filing.beginFiling(documentId, tenantId, firmId)

        // Same canonical destination resolver used by staff approval.
        val destination = resolveDestination(
            clientFileId, tenantId, firmId, financialYear, categoryFolderName, supportedType
        )
        val categoryFolderId = destination.folderId
        val finalPath = destination.path

        // Move both associations: folders are scoped to a client file, while
        // the Files list's Client column is read from client_file_id. The
        // original storage object is untouched (§6).
        val moved = context.moveDocumentToFolder(
            documentId, tenantId, firmId, clientFileId, categoryFolderId
        )
        if (moved == 0) {
            return@withContext autoFail(
                documentId, tenantId, firmId, method,
                clientId, clientFileId, FilingStatus.FAILED,
                "document $documentId not found / not owned by this firm for placement (§8)"
            )
        }

        if (financialYear.isNullOrBlank() || supportedType == null) {
            val reason = buildList {
                if (financialYear.isNullOrBlank()) add("financial year is unavailable; placed under the client category/type folders without a tax-year folder")
                if (supportedType == null) add("document type is unclassified; placed in the category fallback folder")
            }.joinToString("; ")
            filing.markFailed(
                documentId, tenantId, firmId, FilingStatus.EXCEPTION, reason, method,
                categoryFolderId, finalPath
            )
            audit.record(
                action = ReviewAuditRecorder.Actions.FILING_EXCEPTION,
                resourceType = "document_filing",
                details = mapOf(
                    "documentId" to documentId, "clientId" to clientId, "clientFileId" to clientFileId,
                    "finalFolderId" to categoryFolderId, "finalFolderPath" to finalPath,
                    "financialYear" to financialYear, "category" to categoryKey,
                    "documentType" to docType, "status" to FilingStatus.EXCEPTION.name,
                    "reason" to reason, "method" to method.name, "filedBy" to "auto"
                ),
                actorUserId = null,
                resourceId = documentId
            )
            return@withContext FilingOutcome(
                documentId, FilingStatus.EXCEPTION, categoryFolderId, finalPath, financialYear, method, reason
            )
        }

        // Land the attempt: FILING → FILIED + seal the audit chain.
        filing.markFilled(
            documentId = documentId, tenantId = tenantId, firmId = firmId,
            finalFolderId = categoryFolderId, finalFolderPath = finalPath,
            method = method, filedBy = null
        )

        audit.record(
            action = ReviewAuditRecorder.Actions.FILING_COMPLETED,
            resourceType = "document_filing",
            details = mapOf(
                "documentId" to documentId, "firmId" to firmId,
                "clientId" to clientId, "clientFileId" to clientFileId,
                "finalFolderId" to categoryFolderId, "finalFolderPath" to finalPath,
                "financialYear" to financialYear, "category" to categoryKey,
                "method" to method.name, "filedBy" to "auto",
                "lane" to "auto-processed (confidence AUTO_PROCESS, no review queue)"
            ),
            actorUserId = null,
            resourceId = documentId
        )

        FilingOutcome(
            documentId, FilingStatus.FILIED,
            categoryFolderId, finalPath, financialYear, method, null
        )
    }

    /**
     * Match-dominant client-root placement (the auto-lane's advisory depth):
     * the client decision is certain (a ≥ auto-floor single match) but the
     * year / category is undeterminable, so the document is STILL moved into
     * the matched client's file ROOT now and recorded EXCEPTION — retryable
     * by the V10 auto-file drain once a correction / re-classification
     * completes the template. No queue row, no guess (§12): the root is a
     * concrete destination under the right client.
     */
    private data class FilingDestination(val folderId: String, val path: String)

    /**
     * Canonical accountancy destination resolver used by staff and automatic
     * filing. It reuses the existing core folder tree and creates only the
     * approved hierarchy segments. A missing year is intentionally omitted;
     * callers retain an EXCEPTION reason while the safe category/type path
     * remains useful and retryable.
     */
    private fun resolveDestination(
        clientFileId: String,
        tenantId: String,
        firmId: String,
        financialYear: String?,
        categoryFolderName: String,
        documentType: DocumentType?
    ): FilingDestination {
        var parentId: String? = null
        if (!financialYear.isNullOrBlank()) {
            parentId = context.findOrCreateFolder(
                clientFileId, tenantId, firmId, null, props.financialYearFolder(financialYear.trim())
            ).first
        }
        val category = context.findOrCreateFolder(
            clientFileId, tenantId, firmId, parentId, categoryFolderName
        )
        if (documentType == null) return FilingDestination(category.first, category.second)
        val type = context.findOrCreateFolder(
            clientFileId, tenantId, firmId, category.first, documentType.folderName
        )
        return FilingDestination(type.first, type.second)
    }

    private fun autoPlaceAtClientRoot(
        documentId: String, tenantId: String, firmId: String, method: FilingMethod,
        clientId: String, clientFileId: String,
        documentType: String?, category: String?, financialYear: String?,
        reason: String
    ): FilingOutcome = withContext(tenantId, firmId) {
        val provenance = context.documentProvenance(documentId, tenantId, firmId)
        filing.upsertPending(
            documentId = documentId, tenantId = tenantId, firmId = firmId,
            clientId = clientId, clientFileId = clientFileId,
            documentType = documentType, category = category,
            financialYear = financialYear,
            originalFilename = provenance.first,
            originalStorageKey = provenance.second,
            approvedBy = null
        )
        filing.beginFiling(documentId, tenantId, firmId)
        val moved = context.moveDocumentToClientRoot(documentId, tenantId, firmId, clientFileId)
        if (moved == 0) {
            return@withContext autoFail(
                documentId, tenantId, firmId, method,
                clientId, clientFileId, FilingStatus.FAILED,
                "document $documentId not found / not owned by this firm for placement (§8)"
            )
        }
        val rootReason = "placed in the matched client's file ROOT — " + reason +
            "; auto-filed at the client root (match-dominant rule), EXCEPTION until the template can be completed"
        filing.markFailed(documentId, tenantId, firmId, FilingStatus.EXCEPTION, rootReason, method)
        audit.record(
            action = ReviewAuditRecorder.Actions.FILING_EXCEPTION,
            resourceType = "document_filing",
            details = mapOf(
                "documentId" to documentId, "firmId" to firmId,
                "clientId" to clientId, "clientFileId" to clientFileId,
                "status" to FilingStatus.EXCEPTION.name, "reason" to rootReason,
                "method" to method.name, "filedBy" to "auto",
                "lane" to "auto-processed, match-dominant client-root placement"
            ),
            actorUserId = null,
            resourceId = documentId
        )
        FilingOutcome(documentId, FilingStatus.EXCEPTION, null, null, financialYear, method, rootReason)
    }

    /** The auto-processed lane's failure landing (no queue row involved). */
    private fun autoFail(
        documentId: String, tenantId: String, firmId: String,
        method: FilingMethod,
        clientId: String?, clientFileId: String?, status: FilingStatus, reason: String
    ): FilingOutcome {
        filing.upsertPending(
            documentId, tenantId, firmId,
            clientId, clientFileId, null, null, null,
            null, null, null
        )
        filing.beginFiling(documentId, tenantId, firmId)
        val row = filing.markFailed(documentId, tenantId, firmId, status, reason, method)
        audit.record(
            action = if (status == FilingStatus.EXCEPTION) ReviewAuditRecorder.Actions.FILING_EXCEPTION
                else ReviewAuditRecorder.Actions.FILING_FAILED,
            resourceType = "document_filing",
            details = mapOf(
                "documentId" to documentId, "firmId" to firmId,
                "clientId" to clientId, "clientFileId" to clientFileId,
                "status" to status.name, "reason" to reason,
                "method" to method.name, "filedBy" to "auto",
                "lane" to "auto-processed"
            ),
            actorUserId = null,
            resourceId = documentId
        )
        return FilingOutcome(documentId, status, row.finalFolderId, row.finalFolderPath, null, method, reason)
    }

    /** Record a PENDING intent (approval, auto-file off). No placement yet. */
    fun recordApprovalIntent(
        tenantId: String, firmId: String, documentId: String,
        clientId: String?, clientFileId: String?,
        documentType: String?, category: String?, financialYear: String?,
        originalFilename: String?, originalStorageKey: String?, approvedBy: String?
    ): FilingRow = withContext(tenantId, firmId) {
        filing.upsertPending(
            documentId, tenantId, firmId,
            clientId, clientFileId, documentType, category, financialYear,
            originalFilename, originalStorageKey, approvedBy
        )
    }

    /** The current filing record for a document (null when none). */
    fun location(tenantId: String, firmId: String, documentId: String): FilingRow? =
        withContext(tenantId, firmId) { filing.byDocument(documentId, tenantId, firmId) }

    // ── failure path (no false success, §8) ─────────────────────────────────

    /**
     * Enter FILING then land on [status] (FAILED or EXCEPTION), recording
     * [reason]. Creates the PENDING record first if it does not yet exist,
     * so a trigger/retry without a prior approval-intent still has a record
     * to fail on (and to retry). Never throws a domain failure.
     */
    private fun beginFail(
        documentId: String, tenantId: String, firmId: String,
        method: FilingMethod, actor: String?,
        q: DocumentReviewQueueStore.QueueRow,
        clientFileId: String?, status: FilingStatus, reason: String
    ): FilingOutcome {
        filing.upsertPending(
            documentId, tenantId, firmId,
            q.assignedClientId ?: q.suggestedClientId, clientFileId,
            q.assignedDocumentType, q.assignedCategory, null,
            q.originalFilename, null, q.reviewerUserId
        )
        filing.beginFiling(documentId, tenantId, firmId)
        val row = filing.markFailed(
            documentId, tenantId, firmId, status, reason, method
        )
        audit.record(
            action = if (status == FilingStatus.EXCEPTION) ReviewAuditRecorder.Actions.FILING_EXCEPTION
                else ReviewAuditRecorder.Actions.FILING_FAILED,
            resourceType = "document_filing",
            details = mapOf(
                "documentId" to documentId, "firmId" to firmId,
                "clientId" to (q.assignedClientId ?: q.suggestedClientId), "clientFileId" to clientFileId,
                "status" to status.name, "reason" to reason,
                "method" to method.name, "filedBy" to (actor ?: q.reviewerUserId)
            ),
            actorUserId = actor ?: q.reviewerUserId,
            resourceId = documentId
        )
        return FilingOutcome(documentId, status, row.finalFolderId, row.finalFolderPath, null, method, reason)
    }

    /** A human-selected client is a concrete destination even when metadata
     *  is not sufficient for the year/category template yet. Move the file
     *  into that client's root now, retain an EXCEPTION for missing metadata,
     *  and let a later filing retry move it into the proper subfolder. */
    private fun placeAtClientRoot(
        documentId: String, tenantId: String, firmId: String,
        method: FilingMethod, actorUserId: String?,
        q: DocumentReviewQueueStore.QueueRow, clientFileId: String,
        reason: String
    ): FilingOutcome {
        val moved = context.moveDocumentToClientRoot(documentId, tenantId, firmId, clientFileId)
        if (moved == 0) {
            return beginFail(
                documentId, tenantId, firmId, method, actorUserId, q,
                clientFileId, FilingStatus.FAILED,
                "document $documentId not found / not owned by this firm for client assignment"
            )
        }
        return beginFail(
            documentId, tenantId, firmId, method, actorUserId, q,
            clientFileId, FilingStatus.EXCEPTION, reason
        )
    }

    /** Pull a `financialYear` out of the raw metadata JSON (best-effort). */
    private fun extractFinancialYear(metadataJson: String): String? =
        runCatching {
            val node = objectMapper.readTree(metadataJson)
            node.get("financialYear")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
                ?: node.get("taxYear")?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
        }.getOrNull()

    /**
     * Bind the acting tenant context for the scoped store calls, saving and
     * RESTORING the previous binding in the `finally` (not clearing it to
     * null). `file()` rebinds and then calls into [CorrectionService]
     * rebind helpers (effectiveValue) on the SAME thread: those restore the
     * binding they found, so the outer `file()` context survives their
     * return and later sibling store reads (classification, queue) still see
     * a bound tenant. A fresh (unbound) call still ends cleared.
     */
    private inline fun <T> withContext(tenantId: String, firmId: String, block: () -> T): T {
        val prevTenant = TenantContext.tenantId()
        val prevFirm = TenantContext.firmId()
        TenantContext.set(tenantId, firmId)
        return try {
            block()
        } finally {
            if (prevTenant == null) TenantContext.clear()
            else TenantContext.set(prevTenant, prevFirm)
        }
    }
}

/** The filing source (a review-queue item) is absent or not an approved decision. */
class FilingSourceException(message: String) : IllegalStateException(message)
