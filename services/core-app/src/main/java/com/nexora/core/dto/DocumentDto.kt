package com.nexora.core.dto

import jakarta.validation.constraints.NotBlank

data class DocumentResponse(
    val id: String,
    /** NULL for General Inbox documents (`files.client_file_id IS NULL`,
     *  Mode A) — a firm-storage row the capture pipeline files later. */
    val clientFileId: String?,
    val folderId: String?,
    val filename: String,
    val originalName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val sha256: String?,
    val version: Int,
    val isLatest: Boolean,
    val uploadedBy: String?,
    val uploadedAt: String,
    val deletedAt: String?,
    val retentionUntil: String?,
    /** IANA zone the retention expiry was entered in (null when none set). */
    val retentionTimezone: String? = null,
    /** Document status strip (V28): REQUESTED|RECEIVED|SIGNED|LOCKED|PAID|ARCHIVED. */
    val status: String,
    /** Star/Favourites flag (V28). */
    val starred: Boolean = false
)

/**
 * The PRD §10 matching + review read surface for one General Inbox document.
 * Every field is REAL pipeline state (read-only joins over the capture-owned
 * `tenant_common` pipeline tables) — nulls mean "that stage has not produced
 * a row for this document yet" (PENDING, not a default). No mocks.
 *
 * Sources (all tenant + firm scoped, RLS second layer on PostgreSQL):
 *  - [matchingStatus] / [classificationStatus] / [documentType] / [category] /
 *    the two confidences — `document_classification`
 *  - [suggestedClientId] / [suggestedClientName] — the pipeline's OWN
 *    suggestion (classification `matched_client_id`, else the queue item's
 *    `suggested_client_id`), name-resolved through `clients`
 *  - [confidenceDecision] / [explanation] — `document_confidence` (the
 *    evaluator's decision + its reasons list, the "why a client was
 *    suggested or rejected" §3)
 *  - [extracted] — the extracted entities the matcher ran on
 *    (`document_metadata.metadata`)
 *  - [reviewStatus] / [reviewReason] / [assignedClientId] / [assignedClientName]
 *    — `document_review_queue` (the review-required reason §10 + the
 *    reviewer's decision)
 *  - [finalClientId] / [finalClientName] / [finalLocation] / [filingStatus]
 *    — `document_filing` (the FINAL assigned client + placement location §10)
 */
data class InboxMatchingInfo(
    val matchingStatus: String?,
    val classificationStatus: String?,
    val documentType: String?,
    val category: String?,
    /** The classifier's own confidence (0..1). */
    val classificationConfidence: Double?,
    /** The matcher's own confidence (0..1) — the two are NEVER blended (§3). */
    val matchingConfidence: Double?,
    val suggestedClientId: String?,
    val suggestedClientName: String?,
    /** The evaluator's decision: AUTO_PROCESS | REVIEW_REQUIRED | UNMATCHED |
     *  AMBIGUOUS | PROCESSING_FAILED (null = the confidence stage has not
     *  scored this document yet). */
    val confidenceDecision: String?,
    /** The evaluator's explainable reasons (§3 "explain why a client was
     *  suggested or rejected"). Bounded list, verbatim from the confidence row. */
    val explanation: List<String> = emptyList(),
    /** The extracted entities the matching ran on (null = no extraction yet). */
    val extracted: ExtractedMatchingEvidence?,
    /** `document_review_queue.status` (PENDING | APPROVED | CORRECTED | REJECTED;
     *  null = no queue item — an AUTO-processed document skips the queue). */
    val reviewStatus: String?,
    /** The review-required reason §10 (the decision + gate reasons snapshot). */
    val reviewReason: String?,
    /** The reviewer's human assignment (assign-correct / approve-with-client). */
    val assignedClientId: String?,
    val assignedClientName: String?,
    /** The FINAL assigned client (a filing record's, else the review decision's). */
    val finalClientId: String?,
    val finalClientName: String?,
    /** The final placement location §10 (e.g. `FY 2024/25/Source Financial
     *  Records`); null until a filing record exists. */
    val finalLocation: String?,
    /** `document_filing.status` (PENDING | FILING | FILIED | FAILED | EXCEPTION). */
    val filingStatus: String?
)

/** The extracted entities available for client matching (§3 dimensions:
 *  name, registration number, reference, emails, postcode). */
data class ExtractedMatchingEvidence(
    val companyName: String?,
    val clientName: String?,
    val companyRegistrationNumber: String?,
    val clientReferenceNumber: String?,
    val postcodes: List<String> = emptyList(),
    val emails: List<String> = emptyList()
)

/** One General Inbox document (§10): the [DocumentResponse] fields PLUS the
 *  matching/review/filing read surface. `matching` is null only while no
 *  pipeline stage has written any row for the document yet. */
data class InboxDocumentResponse(
    val id: String,
    val clientFileId: String?,
    val folderId: String?,
    val filename: String,
    val originalName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val sha256: String?,
    val version: Int,
    val isLatest: Boolean,
    val uploadedBy: String?,
    val uploadedAt: String,
    val deletedAt: String?,
    val retentionUntil: String?,
    val retentionTimezone: String?,
    val status: String,
    val starred: Boolean,
    val matching: InboxMatchingInfo?
)

data class DocumentVersionResponse(
    val version: Int,
    val filename: String,
    val sizeBytes: Long,
    val sha256: String?,
    val uploadedBy: String?,
    val uploadedAt: String,
    val changeNote: String?
)

data class RenameDocumentRequest(
    @field:NotBlank val newName: String
)

data class MoveDocumentRequest(
    /** Target folder id; null = the client file root. */
    val folderId: String?
)

data class DuplicateDocumentResponse(
    val newDocumentId: String,
    val originalName: String,
    val version: Int
)

data class DuplicateDocumentRequest(
    /** Optional destination folder. Must belong to the document's own
     *  client file; null = the source folder (legacy behaviour). */
    val folderId: String? = null
)

data class SetRetentionRequest(
    /** e.g. RETENTION_7YR / LEGAL_HOLD — informational class label. */
    val retentionClass: String,
    /** ISO-8601 timestamp; must be in the future. The client computes this
     *  as an absolute instant from the wall clock the user picked in the
     *  [retentionTimezone] — the server only stores it. */
    val retentionUntil: String,
    /** IANA time zone ID (e.g. "Asia/Kolkata", "Europe/London") the expiry
     *  was entered in — recorded with the retention details so the UI can
     *  re-display the expiry in the same zone. Optional (null for
     *  pre-timezone calls / server defaults). */
    val retentionTimezone: String? = null
)

data class RetentionResponse(
    val documentId: String,
    val retentionUntil: String,
    val retentionClass: String,
    val deletable: Boolean,
    /** The IANA zone the expiry was entered in, or null when none. */
    val retentionTimezone: String? = null
)

// ── Firm-level recycle bin (aggregate view across the firm's client files) ──

/**
 * One soft-deleted document in the firm-level recycle bin. `deletedByName`
 * is derived from the audit chain (the latest `document.deleted` event for
 * this document) — the `files` table has no deleted_by column, so the
 * display falls back to the user's email, then "Unknown".
 */
data class RecycleBinItem(
    val documentId: String,
    val clientFileId: String,
    val originalName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val version: Int,
    val deletedAt: String,
    val clientName: String?,
    val clientFileName: String?,
    val deletedByName: String,
    val retentionUntil: String?
)

/** Paged + sorted slice of the firm recycle bin. */
data class RecycleBinPage(
    val items: List<RecycleBinItem>,
    val totalElements: Long,
    val page: Int,
    val size: Int,
    val totalPages: Int,
    val hasNext: Boolean,
    val hasPrevious: Boolean
)

/**
 * Outcome of a firm-level "purge all". Skipped items are NEVER deleted:
 * retention-protected documents refuse purge (the same rule the single-item
 * purge enforces) and items in client files the caller cannot write stay.
 */
data class PurgeAllResponse(
    val purged: Int,
    val skippedRetention: Int,
    val skippedNoWriteAccess: Int,
    val skippedRecoveryWindow: Int
)

/**
 * Outcome of a firm-level "restore all" (the recycle-bin head "Restore
 * all" action). Skipped items are NEVER forced: retention-protected
 * documents refuse restore and items in client files the caller cannot
 * write stay deleted (same skip rules as [PurgeAllResponse]).
 */
data class RestoreAllResponse(
    val restored: Int,
    val skippedRetention: Int,
    val skippedNoWriteAccess: Int
)

/**
 * Body for the firm recycle-bin bulk actions (`/purge-all`, `/restore-all`).
 * [documentIds] scopes the action to a selection; empty/absent means "every
 * item the caller can reach". Selections are always still filtered through
 * the retention + write-grant gates — a check in the UI can never force an
 * action the caller is not allowed to run.
 */
data class RecycleBinBulkRequest(
    val documentIds: List<String> = emptyList()
)

/**
 * One live document in the firm-wide media listing (Videos / Photos /
 * Audio sections). It re-uses the SAME `files` rows Smart Drive lists —
 * never a duplicate record — and carries the client-file + folder context
 * so a row can deep-link into Smart Drive's preview / download / version
 * features. The caller filters by MIME family (video / image / audio).
 */
data class MediaDocument(
    val documentId: String,
    val clientFileId: String,
    val clientFileName: String?,
    val folderPath: String?,
    val originalName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val version: Int,
    val uploadedAt: String
)

// ── Drive v2 (V28): document status strip + star + bulk ops + disposal ────

/** The document status strip (§7.2): one of REQUESTED|RECEIVED|SIGNED|LOCKED|PAID|ARCHIVED. */
data class SetDocumentStatusRequest(
    @field:NotBlank val status: String
)

data class StatusResponse(
    val documentId: String,
    val status: String
)

/** Bulk document ops (§7.4): the ids move together (or are operated on).
 *  The controller binds this with @RequestBody; no field annotation needed.
 *  [targetFolderId] is the destination folder for move/copy (null = the
 *  client file root); it is ignored by bulk delete. */
data class BulkDocumentsRequest(
    val documentIds: List<String>,
    val targetFolderId: String? = null
)

data class BulkResult(
    val affected: Int,
    val skipped: List<String>
)

/** A deletion/disposal certificate (§8): proof the bytes were removed. */
data class DeletionCertificate(
    val documentId: String,
    val originalName: String,
    val sha256: String?,
    val sizeBytes: Long,
    val purgedAt: String,
    val storageObjectsPurged: Int,
    val certificateId: String
)
