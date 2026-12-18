package com.haawks.core.service

import com.haawks.core.dto.DuplicateDocumentRequest
import com.haawks.core.dto.DuplicateDocumentResponse
import com.haawks.core.dto.MoveDocumentRequest
import com.haawks.core.dto.RenameDocumentRequest
import com.haawks.core.dto.SetRetentionRequest
import com.haawks.core.dto.RetentionResponse
import com.haawks.core.dto.RecycleBinItem
import com.haawks.core.dto.RecycleBinPage
import com.haawks.core.dto.PurgeAllResponse
import com.haawks.core.dto.RecycleBinBulkRequest
import com.haawks.core.dto.RestoreAllResponse
import com.haawks.core.dto.MediaDocument
import com.haawks.core.dto.OcrExtractionPage
import com.haawks.core.dto.OcrExtractionResponse
import com.haawks.core.dto.DocumentResponse
import com.haawks.core.dto.DocumentVersionResponse
import com.haawks.core.exception.AccessDeniedException
import com.haawks.core.exception.ConflictException
import com.haawks.core.exception.NotFoundException
import com.haawks.shared.tenant.TenantContext
import com.haawks.core.storage.Sha256
import com.haawks.core.storage.WasabiStorageService
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Sprint 3 — document file ops on `tenant_common.files` + `file_versions`
 * (§7.4, §8, §10): versioning with restore, rename/move/duplicate, and the
 * recycle bin with retention-aware delete refusal.
 *
 * Object-storage model (S3/Wasabi):
 *  - Every upload stores an immutable object at a tenant-scoped key
 *    (clientFileId/documentId-name). A re-upload into the same folder
 *    creates a NEW version of the SAME document row, never a duplicate row.
 *  - Restore = a new version pointing at the historical object
 *    (wasabi.copyObject) — the old object is never mutated.
 *  - Recycle bin = soft delete (`deleted_at`); restore clears it. A
 *    document under retention (`retention_until > now`) REFUSES deletion.
 *    A user may permanently purge a recycle-bin item at any time unless
 *    active retention blocks deletion; the firm recovery-window setting does
 *    not delay an explicit manual purge.
 *
 * Access: every op runs under `client_file:write` + an object-level grant
 * on the client file (FIRM_ADMIN "*" bypasses, same tier as upload).
 */
@Service
class DocumentOpsService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val clientFileService: ClientFileService,
    private val wasabi: WasabiStorageService,
    private val audit: AuditRecorder
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** The active caller id (for audit + grant checks). */
    private fun caller(): String? = clientFileService.callerUserIdForGrants()

    // ── List / versions ──────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun list(
        clientFileId: UUID,
        folderId: UUID? = null,
        includeDeleted: Boolean = false,
        sortBy: String? = null,
        sortDir: String? = null,
        starredOnly: Boolean = false
    ): List<DocumentResponse> {
        val cfId = clientFileService.resolveClientFile(clientFileId)
        val userId = clientFileService.callerUserIdForGrants() ?: throw AccessDeniedException("Unauthenticated")
        clientFileService.enforceObjectGrant(cfId, userId, "read")

        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val deletedFilter = if (includeDeleted) "" else " AND f.deleted_at IS NULL"
        val folderFilter = if (folderId != null) " AND f.folder_id = :folderId" else ""
        val starFilter = if (starredOnly) " AND f.is_starred = TRUE" else ""
        // Sort: name (original_name) or date (uploaded_at), ascending/descending.
        // Starred floats to the top in both directions, then the chosen order.
        val col = when (sortBy?.lowercase()) {
            "name" -> "f.original_name"
            else -> "f.uploaded_at"
        }
        val dir = if (sortDir?.equals("asc", true) == true) "ASC" else "DESC"
        return jdbc.query(
            """
            SELECT f.id, f.client_file_id, f.folder_id, f.filename, f.original_name,
                   f.mime_type, f.size_bytes, f.sha256, f.version, f.is_latest,
                   f.uploaded_by, f.uploaded_at, f.deleted_at, f.retention_until,
                   f.retention_timezone, f.status, f.is_starred
            FROM tenant_common.files f
            WHERE f.client_file_id = :cfid AND f.tenant_id = :tid$folderFilter$deletedFilter$starFilter
            ORDER BY f.is_starred DESC, $col $dir
            """.trimIndent(),
            mapOf(
                "cfid" to cfId, "tid" to tenantId,
                "folderId" to (folderId ?: UUID(0, 0)),
                "includeDeleted" to includeDeleted
            )
        ) { rs, _ ->
            DocumentResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                clientFileId = rs.getObject("client_file_id", UUID::class.java).toString(),
                folderId = rs.getObject("folder_id", UUID::class.java)?.toString(),
                filename = rs.getString("filename"),
                originalName = rs.getString("original_name"),
                mimeType = rs.getString("mime_type"),
                sizeBytes = rs.getLong("size_bytes"),
                sha256 = rs.getString("sha256"),
                version = rs.getInt("version"),
                isLatest = rs.getBoolean("is_latest"),
                uploadedBy = rs.getObject("uploaded_by", UUID::class.java)?.toString(),
                uploadedAt = rs.getTimestamp("uploaded_at").toInstant().toString(),
                deletedAt = rs.getTimestamp("deleted_at")?.toInstant()?.toString(),
                retentionUntil = rs.getTimestamp("retention_until")?.toInstant()?.toString(),
                retentionTimezone = rs.getString("retention_timezone"),
                status = rs.getString("status") ?: "REQUESTED",
                starred = rs.getBoolean("is_starred")
            )
        }
    }

    @Transactional(readOnly = true)
    fun versions(documentId: UUID): List<DocumentVersionResponse> {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        // V30: object-level grant check (was tenant-scoped existence only —
        // any client_file:read role holder could enumerate version metadata
        // of a document in a file they have no grant on).
        val doc = requireDoc(documentId, tenantId)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "read")
        val docId = documentId

        return jdbc.query(
            """
            SELECT v.version, v.filename, v.size_bytes, v.sha256, v.uploaded_by,
                   v.uploaded_at, v.change_note
            FROM tenant_common.file_versions v
            WHERE v.file_id = :id
            ORDER BY v.version DESC
            """.trimIndent(),
            mapOf("id" to docId, "tid" to tenantId)
        ) { rs, _ ->
            DocumentVersionResponse(
                version = rs.getInt("version"),
                filename = rs.getString("filename"),
                sizeBytes = rs.getLong("size_bytes"),
                sha256 = rs.getString("sha256"),
                uploadedBy = rs.getObject("uploaded_by", UUID::class.java)?.toString(),
                uploadedAt = rs.getTimestamp("uploaded_at").toInstant().toString(),
                changeNote = rs.getString("change_note")
            )
        }
    }

    /** Restore a prior version: copies the historical object to a new key
     *  and records a NEW version (history is never mutated). */
    @Transactional
    fun restoreVersion(documentId: UUID, version: Int): DocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val actor = UUID.fromString(userId)

        val doc = requireDoc(documentId, tenantId)
        require(doc.deletedAt == null) { "Document is in the recycle bin" }

        // Version restore rebuilds the storage key under the client file, so
        // General Inbox documents (client_file_id IS NULL) have no target —
        // a clean 404, not a "null/…" key.
        val cfId = doc.clientFileId
            ?: throw NotFoundException("Version restore is not available for General Inbox documents")

        clientFileService.enforceObjectGrant(cfId, userId, "write")

        // NOTE: file_versions carries no tenant_id column — V9's RLS policy
        // scopes it through the parent files row, so filter on file_id only.
        val target = jdbc.query(
            """
            SELECT version, storage_key, size_bytes, sha256
            FROM tenant_common.file_versions
            WHERE file_id = :id AND version = :v
            """.trimIndent(),
            mapOf("id" to documentId, "v" to version)
        ) { rs, _ ->
            mapOf(
                "version" to rs.getInt("version"),
                "storage_key" to rs.getString("storage_key"),
                "size_bytes" to rs.getLong("size_bytes"),
                "sha256" to rs.getString("sha256")
            )
        }.firstOrNull()
            ?: throw NotFoundException("Version $version not found for document")

        val newVersion = doc.version + 1
        val sourceKey = target["storage_key"] as String
        val newKey = "$tenantId/$firmId/$cfId/$documentId-v$newVersion-${UUID.randomUUID()}"
        try {
            wasabi.copyObject(sourceKey, newKey)
        } catch (e: Exception) {
            log.warn("copyObject failed; falling back to download+upload for $documentId v$version", e)
            val stream = wasabi.download(sourceKey)
            val bytes = stream.readAllBytes()
            wasabi.upload(newKey, ByteArrayInputStream(bytes), bytes.size.toLong(), "application/octet-stream")
        }

        jdbc.update(
            """
            UPDATE tenant_common.files
            SET version = :v, storage_key = :key, is_latest = TRUE, size_bytes = :size, sha256 = :sha
            WHERE id = :id AND tenant_id = :tid
            """.trimIndent(),
            mapOf("v" to newVersion, "key" to newKey, "size" to target["size_bytes"], "sha" to target["sha256"], "id" to documentId, "tid" to tenantId)
        )
        jdbc.update(
            """
            INSERT INTO tenant_common.file_versions
              (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by, change_note)
            VALUES (gen_random_uuid(), :id, :v, :name, :key, :size, :sha, :actor, 'Restored from version ' || :oldV)
            """.trimIndent(),
            mapOf(
                "id" to documentId, "v" to newVersion, "name" to doc.originalName,
                "key" to newKey, "size" to target["size_bytes"], "sha" to target["sha256"],
                "actor" to actor, "oldV" to version
            )
        )

        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_VERSION_RESTORED,
            resourceType = "document",
            details = mapOf(
                "document_id" to documentId.toString(),
                "from_version" to version,
                "to_version" to newVersion,
                "storage_key" to newKey
            ),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return requireDoc(documentId, tenantId).toResponse()
    }

    // ── Preview (Week 3 FR-05: preview without download) ────────────────────

    /** Which viewer the frontend should open for a document's MIME type. */
    private fun previewTypeFor(mime: String?, name: String?): String {
        val m = (mime ?: "").lowercase()
        val ext = (name?.substringAfterLast('.', "") ?: "").lowercase()
        return when {
            m == "application/pdf" || ext == "pdf" -> "pdf"
            m.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "tiff", "tif", "heic", "heif") -> "image"
            m.startsWith("video/") || ext in setOf("mp4", "mov", "m4v", "webm") -> "video"
            m.startsWith("audio/") || ext in setOf("mp3", "wav", "ogg", "oga", "m4a", "aac", "flac", "opus") -> "audio"
            m == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ||
                ext == "docx" -> "docx"
            m == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" ||
                m == "text/csv" || ext in setOf("xlsx", "csv") -> "xlsx"
            m == "application/vnd.openxmlformats-officedocument.presentationml.presentation" ||
                m == "application/vnd.ms-powerpoint" ||
                ext in setOf("pptx", "ppt") -> "pptx"
            m.startsWith("video/") || ext in setOf("mp4", "webm", "ogv", "mov") -> "video"
            m.startsWith("audio/") || ext in setOf("mp3", "wav", "ogg", "m4a", "aac") -> "audio"
            else -> "unsupported"
        }
    }

    /** Document metadata + which viewer to open. Audits `document.previewed`. */
    data class PreviewMeta(
        val id: String,
        val originalName: String,
        val mimeType: String?,
        val sizeBytes: Long,
        val sha256: String?,
        val version: Int,
        val previewType: String,
        val retentionUntil: String?,
        val retentionClass: String?,
        /** IANA zone the retention expiry was entered in (null when none). */
        val retentionTimezone: String?,
        val uploadedByName: String? = null
    )

    // Not read-only: this method records a `document.previewed` audit event
    // (an INSERT) — a read-only transaction would make Postgres refuse the
    // write and the event would be silently lost.
    @Transactional
    fun previewMeta(documentId: UUID): PreviewMeta {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        require(doc.deletedAt == null) { "Document is in the recycle bin" }
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "preview")
        val details = jdbc.query(
            """SELECT f.retention_class,
                      COALESCE(NULLIF(trim(concat_ws(' ', u.first_name, u.last_name)), ''), u.email) AS uploader
               FROM tenant_common.files f
               LEFT JOIN tenant_common.users u ON u.id=f.uploaded_by AND u.deleted_at IS NULL
               WHERE f.id=:id AND f.tenant_id=:tid""",
            mapOf("id" to documentId, "tid" to tenantId)
        ) { rs, _ -> rs.getString("retention_class") to rs.getString("uploader") }.firstOrNull()
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_PREVIEWED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "version" to doc.version),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return PreviewMeta(
            id = documentId.toString(),
            originalName = doc.originalName,
            mimeType = doc.mimeType,
            sizeBytes = doc.sizeBytes,
            sha256 = doc.sha256,
            version = doc.version,
            previewType = previewTypeFor(doc.mimeType, doc.originalName),
            retentionUntil = doc.retentionUntil?.toString(),
            retentionClass = details?.first,
            uploadedByName = details?.second,
            retentionTimezone = doc.retentionTimezone
        )
    }

    /** Stream a document version's bytes for in-app preview. Streaming the
     *  same object-storage path as download; audit records the preview.
     *  Not read-only for the same reason as [previewMeta]: it writes an
     *  audit event. */
    @Transactional
    fun previewStream(documentId: UUID, version: Int? = null): DocumentDownload {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        require(doc.deletedAt == null) { "Document is in the recycle bin" }
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "preview")

        val (key, length) = if (version == null) {
            doc.storageKey to doc.sizeBytes
        } else {
            // A version the document does not have is "not found" (404), not a
            // client 400 — the same shape as a missing document id.
            if (version < 1 || version > doc.version) {
                throw NotFoundException("Version $version not found for document")
            }
            val target = jdbc.query(
                """
                SELECT storage_key, size_bytes FROM tenant_common.file_versions
                WHERE file_id = :id AND version = :v
                """.trimIndent(),
                mapOf("id" to documentId, "v" to version)
            ) { rs, _ -> rs.getString("storage_key") to rs.getLong("size_bytes") }.firstOrNull()
                ?: throw NotFoundException("Version $version not found for document")
            target
        }

        val stream = wasabi.download(key)
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_PREVIEWED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "version" to (version ?: doc.version)),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return DocumentDownload(
            originalName = doc.originalName,
            mimeType = doc.mimeType,
            sizeBytes = length,
            version = version ?: doc.version,
            stream = stream
        )
    }

    /** One document's activity feed: its audit events, newest first, with
     *  the actor's display name (same join as [ClientActivityService]). */
    data class DocumentActivity(
        val action: String,
        val actorName: String?,
        val occurredAt: String,
        val details: Map<String, Any?>
    )

    @Transactional(readOnly = true)
    fun activity(documentId: UUID): List<DocumentActivity> {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "read")
        val docId = documentId.toString()
        return jdbc.query(
            """
            SELECT ae.action, ae.occurred_at, ae.details,
                   u.first_name, u.last_name, u.email
            FROM tenant_common.audit_events ae
            LEFT JOIN tenant_common.users u
                   ON u.id = ae.actor_user_id AND u.deleted_at IS NULL
            WHERE ae.tenant_id = :tid AND ae.chain_seq IS NOT NULL
              AND (ae.resource_id::text = :rid
                   OR ae.details::jsonb->>'document_id' = :rid
                   OR ae.details::jsonb->>'new_document_id' = :rid
                   OR ae.details::jsonb->>'source_document_id' = :rid)
            ORDER BY ae.occurred_at DESC
            LIMIT 100
            """.trimIndent(),
            mapOf("tid" to tenantId, "rid" to docId)
        ) { rs, _ ->
            val first = rs.getString("first_name")
            val last = rs.getString("last_name")
            val email = rs.getString("email")
            val name = if (first.isNullOrBlank() && last.isNullOrBlank()) {
                email ?: (first ?: "")
            } else {
                listOfNotNull(first?.takeIf { it.isNotBlank() }, last?.takeIf { it.isNotBlank() }).joinToString(" ")
            }
            DocumentActivity(
                action = rs.getString("action"),
                actorName = name.ifBlank { null },
                occurredAt = rs.getTimestamp("occurred_at").toInstant().toString(),
                details = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
                    .readValue(
                        rs.getString("details") ?: "{}",
                        object : com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Any?>>() {}
                    )
            )
        }
    }

    // ── OCR extraction status + text (read-only consumer) ───────────────────
    //
    // Read-only projection of the capture pipeline's OCR state for one document
    // — the "accessibility consumer" surface the frontend polls after an upload
    // (upload → document capture → OCR → extracted text). The data lives in
    // `tenant_common.document_processing_jobs` (V1) + `tenant_common.
    // extraction_results` (V4), both owned by the capture pipeline; core-app
    // reads them as the `haawks_app` role, whose RLS tenant policy scopes every
    // row to the request's bound tenant (an empty tenant GUC fails closed).
    // No new migration or grant is needed — both tables already
    // `GRANT SELECT … TO haawks_app`.

    /** Tolerates the pipeline's extra per-page keys (e.g. `fallbackUsed`). */
    private val ocrJson = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    @Transactional(readOnly = true)
    fun ocrExtraction(documentId: UUID, clientFileId: UUID): OcrExtractionResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        // Cross-check the path's client file against the document's ACTUAL
        // relationship (fail-closed): a General Inbox document has no client
        // file (client_file_id IS NULL) and a document in a different client
        // file is not reachable through this path — both are a clean 404,
        // never a NullPointerException / 500.
        val cfId = doc.clientFileId
            ?: throw NotFoundException("Document is not in a client file")
        if (cfId != clientFileId) {
            throw NotFoundException("Document not found in this client file")
        }
        clientFileService.enforceObjectGrant(cfId, userId, "read")
        return buildOcrExtraction(documentId, doc, tenantId)
    }

    /**
     * General Inbox (Mode A) OCR surface: the same read-only projection as
     * [ocrExtraction] but for a firm-storage document whose `client_file_id`
     * is NULL. Authorization is the inbox model — an active account + the
     * caller's verified tenant/firm context (no object-level client-file grant
     * applies, there is no client file). RLS on both tables scopes the rows
     * to the caller's tenant + firm, so a foreign document is a clean 404.
     */
    @Transactional(readOnly = true)
    fun inboxOcrExtraction(documentId: UUID): OcrExtractionResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        if (doc.clientFileId != null) {
            // The document has a client file (never uploaded, or already
            // FILED into one) → the Mode B object-grant gate applies, not the
            // firm-level inbox gate. (A filing transition must never loosen
            // authorization.)
            clientFileService.enforceObjectGrant(doc.clientFileId, userId, "read")
        } else {
            requireInboxAccess(doc, userId, "read")
        }
        return buildOcrExtraction(documentId, doc, tenantId)
    }

    /** The OCR job + result queries + four-state status derivation, shared by
     *  the client-file and General Inbox endpoints (the auth differs; the read
     *  is identical and read-only). */
    private fun buildOcrExtraction(documentId: UUID, doc: DocRow, tenantId: UUID): OcrExtractionResponse {
        val params = mapOf("docId" to documentId, "tid" to tenantId)

        // Latest processing job for this document (its newest capture event).
        // The pipeline persists the extraction row BEFORE it flips the job to
        // PROCESSED, so a job with no result row is only ever QUEUED/PROCESSING
        // (or transiently PROCESSED-before-the-row-is-visible) — a safe basis
        // for a four-state UI.
        val job = jdbc.query(
            """
            SELECT status, last_error, enqueued_at
            FROM tenant_common.document_processing_jobs
            WHERE document_id = :docId AND tenant_id = :tid
            ORDER BY enqueued_at DESC
            LIMIT 1
            """.trimIndent(),
            params
        ) { rs, _ ->
            mapOf(
                "status" to rs.getString("status"),
                "last_error" to rs.getString("last_error"),
                "enqueued_at" to (rs.getTimestamp("enqueued_at")?.toInstant())
            )
        }.firstOrNull()

        val result = jdbc.query(
            """
            SELECT status, last_error, total_pages, failed_pages, avg_confidence,
                   pages, combined, method_counts, extracted_at
            FROM tenant_common.extraction_results
            WHERE document_id = :docId AND tenant_id = :tid
            ORDER BY extracted_at DESC
            LIMIT 1
            """.trimIndent(),
            params
        ) { rs, _ ->
            mapOf(
                "status" to rs.getString("status"),
                "last_error" to rs.getString("last_error"),
                "total_pages" to ocrNullableInt(rs, "total_pages"),
                "failed_pages" to ocrNullableInt(rs, "failed_pages"),
                "avg_confidence" to ocrNullableDouble(rs, "avg_confidence"),
                "pages" to rs.getString("pages"),
                "combined" to rs.getString("combined"),
                "method_counts" to rs.getString("method_counts"),
                "extracted_at" to (rs.getTimestamp("extracted_at")?.toInstant())
            )
        }.firstOrNull()

        // Derive the stable UI status. A result row wins (SUCCESS/PARTIAL →
        // COMPLETED, FAILED → FAILED); then a terminal job failure; then an
        // in-flight job; then "nothing captured yet".
        val status = when {
            result != null -> when (result["status"] as String) {
                "SUCCESS", "PARTIAL" -> "COMPLETED"
                else -> "FAILED"
            }
            job != null -> when (job["status"] as String) {
                "FAILED" -> "FAILED"
                else -> "PROCESSING" // QUEUED | PROCESSING | transient PROCESSED
            }
            else -> "PENDING"
        }

        return OcrExtractionResponse(
            documentId = documentId.toString(),
            version = doc.version,
            status = status,
            ocrStatus = result?.get("status") as String?,
            lastError = (result?.get("last_error") as String?) ?: (job?.get("last_error") as String?),
            totalPages = result?.get("total_pages") as Int?,
            failedPages = result?.get("failed_pages") as Int?,
            avgConfidence = result?.get("avg_confidence") as Double?,
            methodCounts = parseMethodCounts(result?.get("method_counts") as String?),
            combinedText = result?.get("combined") as String?,
            pages = parseOcrPages(result?.get("pages") as String?),
            extractedAt = (result?.get("extracted_at") as Instant?)?.toString(),
            enqueuedAt = (job?.get("enqueued_at") as Instant?)?.toString()
        )
    }

    /**
     * General Inbox document listing (Mode A "tray"): the caller's firm's
     * unfiled documents (`client_file_id IS NULL`), newest first. These are
     * firm-storage rows — the capture pipeline files them into a client file
     * later — so a filed document leaves the tray on its own.
     *
     * The `files` RLS policy scopes `client_file_id IS NULL` rows to the whole
     * TENANT (there is no client file to anchor a firm), so the firm boundary
     * is enforced here explicitly: `f.firm_id = :fid`. Cross-firm inbox
     * documents are never returned; the caller's active-account gate applies
     * to the whole listing.
     */
    @Transactional(readOnly = true)
    fun inboxDocuments(includeDeleted: Boolean = false): List<com.haawks.core.dto.InboxDocumentResponse> {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        if (!clientFileService.accountIsActive(userId)) {
            throw AccessDeniedException("Account is deactivated")
        }
        val deletedFilter = if (includeDeleted) "" else " AND f.deleted_at IS NULL"
        val base = jdbc.query(
            """
            SELECT f.id, f.client_file_id, f.folder_id, f.filename, f.original_name,
                   f.mime_type, f.size_bytes, f.sha256, f.version, f.is_latest,
                   f.uploaded_by, f.uploaded_at, f.deleted_at, f.retention_until,
                   f.retention_timezone, f.status, f.is_starred
            FROM tenant_common.files f
            WHERE f.client_file_id IS NULL AND f.tenant_id = :tid AND f.firm_id = :fid$deletedFilter
            ORDER BY f.uploaded_at DESC
            """.trimIndent(),
            mapOf("tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            DocumentResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                clientFileId = null,
                folderId = rs.getObject("folder_id", UUID::class.java)?.toString(),
                filename = rs.getString("filename"),
                originalName = rs.getString("original_name"),
                mimeType = rs.getString("mime_type"),
                sizeBytes = rs.getLong("size_bytes"),
                sha256 = rs.getString("sha256"),
                version = rs.getInt("version"),
                isLatest = rs.getBoolean("is_latest"),
                uploadedBy = rs.getObject("uploaded_by", UUID::class.java)?.toString(),
                uploadedAt = rs.getTimestamp("uploaded_at").toInstant().toString(),
                deletedAt = rs.getTimestamp("deleted_at")?.toInstant()?.toString(),
                retentionUntil = rs.getTimestamp("retention_until")?.toInstant()?.toString(),
                retentionTimezone = rs.getString("retention_timezone"),
                status = rs.getString("status") ?: "REQUESTED",
                starred = rs.getBoolean("is_starred")
            )
        }

        // §10 read surface: enrich each inbox document with the capture
        // pipeline's OWN decisions (classification / confidence / review
        // queue / filing) — all read-only, tenant + firm scoped. No mocks;
        // an empty pipeline → `matching = null` (PENDING), never fabricated.
        val docIds = base.map { it.id }
        if (docIds.isEmpty()) return base.map { it.toInbox() }

        val tid = tenantId.toString()
        val fid = firmId.toString()

        // One read per pipeline table, keyed by document_id (the `files`
        // listing already scoped the set; tenant + firm explicit + RLS second
        // layer). Missing rows → an absent key → that stage is PENDING.
        val cls = pipelineMap("document_classification",
            "document_id, matching_status, classification_status, document_type, category, " +
                "classification_confidence, matching_confidence, matched_client_id", tid, fid, docIds)
        val conf = pipelineMap("document_confidence",
            "document_id, decision, classification_confidence, matching_confidence, result", tid, fid, docIds)
        val meta = pipelineMap("document_metadata",
            "document_id, metadata", tid, fid, docIds)
        val queue = pipelineMap("document_review_queue",
            "document_id, status, review_reason, suggested_client_id, assigned_client_id, assigned_document_type, assigned_category",
            tid, fid, docIds)
        val filing = pipelineMap("document_filing",
            "document_id, status, client_id, final_folder_path, method, original_filename", tid, fid, docIds)

        // Resolve the client display names for every referenced client id.
        val clientRefs = (cls.values.map { it["matched_client_id"] as? String } +
            queue.values.map { (it["suggested_client_id"] as? String) ?: (it["assigned_client_id"] as? String) } +
            queue.values.map { it["assigned_client_id"] as? String } +
            filing.values.map { it["client_id"] as? String })
            .filterNotNull().distinct()
        val clientNames = if (clientRefs.isEmpty()) emptyMap()
        else jdbc.query(
            "SELECT id, name FROM tenant_common.clients WHERE id IN (:ids) AND tenant_id = :tid AND firm_id = :fid",
            org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                .addValue("ids", clientRefs.map { UUID.fromString(it) }).addValue("tid", tenantId).addValue("fid", firmId),
            { rs, _ -> (rs.getObject("id", UUID::class.java).toString()) to rs.getString("name") }
        ).toMap()

        fun nameOf(id: String?): String? = id?.let { clientNames[it] }

        val objectMapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
        return base.map { d ->
            val c = cls[d.id]
            val cf = conf[d.id]
            val q = queue[d.id]
            val fl = filing[d.id]
            val metaJson = meta[d.id]?.get("metadata") as? String
            val confJson = cf?.get("result") as? String
            val matching = buildInboxMatchingInfo(
                c = c, confRow = cf, queueRow = q, filingRow = fl,
                metaJson = metaJson, confJson = confJson, objectMapper = objectMapper,
                nameOf = { id -> nameOf(id) }
            )
            d.toInbox(matching)
        }
    }

    private fun DocumentResponse.toInbox(matching: com.haawks.core.dto.InboxMatchingInfo? = null):
        com.haawks.core.dto.InboxDocumentResponse =
        com.haawks.core.dto.InboxDocumentResponse(
            id = id, clientFileId = clientFileId, folderId = folderId,
            filename = filename, originalName = originalName, mimeType = mimeType,
            sizeBytes = sizeBytes, sha256 = sha256, version = version, isLatest = isLatest,
            uploadedBy = uploadedBy, uploadedAt = uploadedAt, deletedAt = deletedAt,
            retentionUntil = retentionUntil, retentionTimezone = retentionTimezone,
            status = status, starred = starred, matching = matching
        )

    /** Fetch a pipeline table's rows for the given document ids, keyed by
     *  document_id (one round-trip; tenant + firm scoped, RLS second layer). */
    private fun pipelineMap(
        table: String, selectCols: String,
        tid: String, fid: String, docIds: List<String>
    ): Map<String, Map<String, Any?>> {
        val src = org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
            // These columns are PostgreSQL UUIDs. Binding String values makes
            // PostgreSQL compare uuid = varchar (which fails with an operator
            // error and turns the whole Firm Inbox request into HTTP 500).
            .addValue("docIds", docIds.map { UUID.fromString(it) })
            .addValue("tid", UUID.fromString(tid))
            .addValue("fid", UUID.fromString(fid))
        val cols = selectCols.split(",").map { it.trim() }
        return jdbc.query(
            "SELECT $selectCols FROM tenant_common.$table " +
                "WHERE document_id IN (:docIds) AND tenant_id = :tid AND firm_id = :fid",
            src,
            { rs, _ ->
                val id = rs.getString(cols.first())
                val m = cols.drop(1).associate { col ->
                    col to when (col) {
                        "classification_confidence", "matching_confidence" -> {
                            // Read first, THEN test wasNull (wasNull reflects the last read column).
                            val d = rs.getDouble(col)
                            if (rs.wasNull()) null else d
                        }
                        "result", "metadata" ->
                            // JSONB (Postgres) / TEXT (H2). getString yields the
                            // JSON document as a string on BOTH drivers — getObject
                            // would hand back a PGobject on Postgres that is not a
                            // String, and `as? String` would silently be null.
                            try { rs.getString(col) } catch (_: Exception) { null }
                        else ->
                            try {
                                val v = rs.getObject(col)
                                when (v) {
                                    // Postgres returns UUID columns as java.util.UUID (H2 as
                                    // String). Normalize to String here so the `as? String`
                                    // reads at the call sites resolve on the live driver —
                                    // otherwise the uuid-typed id columns stay null and no
                                    // client name ever resolves in the §10 inbox surface.
                                    is java.sql.Timestamp -> v.toInstant().toString()
                                    is java.util.UUID -> v.toString()
                                    else -> v
                                }
                            } catch (_: Exception) { null }
                    }
                }
                id to m
            }
        ).toMap()
    }

    /** Assemble the §10 matching read surface from the raw pipeline rows. */
    private fun buildInboxMatchingInfo(
        c: Map<String, Any?>?,
        confRow: Map<String, Any?>?,
        queueRow: Map<String, Any?>?,
        filingRow: Map<String, Any?>?,
        metaJson: String?,
        confJson: String?,
        objectMapper: com.fasterxml.jackson.databind.ObjectMapper,
        nameOf: (String?) -> String?
    ): com.haawks.core.dto.InboxMatchingInfo? {
        val mapper = objectMapper
        fun json(s: String?): com.fasterxml.jackson.databind.JsonNode? =
            s?.let { runCatching { mapper.readTree(it) }.getOrNull() }

        val meta = json(metaJson)
        val extracted = meta?.takeIf { !it.isNull }?.let { m ->
            // A JSON null field → Kotlin null (never the "" that asText() gives a missing node).
            val text: (com.fasterxml.jackson.databind.JsonNode) -> String? = { n ->
                n.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
            }
            val strList: (com.fasterxml.jackson.databind.JsonNode) -> List<String> = { n ->
                n.takeIf { it.isArray }?.map { text(it) }?.filterNotNull() ?: emptyList()
            }
            // path() — never null: a MISSING key (legacy extraction shapes that
            // predate a field, e.g. no companyName) yields a MissingNode, and a
            // non-object document yields MissingNode for every key. get(...) would
            // return Java null for an absent key and NPE the whole inbox request.
            com.haawks.core.dto.ExtractedMatchingEvidence(
                companyName = text(m.path("companyName")),
                clientName = text(m.path("clientName")),
                companyRegistrationNumber = text(m.path("companyRegistrationNumber")),
                clientReferenceNumber = text(m.path("clientReferenceNumber")),
                postcodes = strList(m.path("postcodes")),
                emails = strList(m.path("emails"))
            )
        }

        val confResult = json(confJson)
        val explanation = confResult
            ?.get("confidenceEvaluation")?.get("reasons")
            ?.takeIf { it.isArray && it.size() > 0 }
            ?.map { it.asText() }
            ?: emptyList()
        // The confidence row's OWN decision is authoritative; fall back to the
        // evaluator's stored overall decision only if the column is absent.
        val confidenceDecision = confRow?.get("decision") as? String
            ?: confResult?.get("confidenceEvaluation")?.get("overallDecision")?.asText()

        val suggestedClientId = (c?.get("matched_client_id") as? String)
            ?: (queueRow?.get("suggested_client_id") as? String)
        val assignedClientId = queueRow?.get("assigned_client_id") as? String
        val finalClientId = filingRow?.get("client_id") as? String
            ?: assignedClientId

        // Only build the block when ANY stage produced a row / evidence.
        val hasAnything = c != null || confRow != null || queueRow != null ||
            filingRow != null || extracted != null
        if (!hasAnything) return null

        return com.haawks.core.dto.InboxMatchingInfo(
            matchingStatus = c?.get("matching_status") as? String,
            classificationStatus = c?.get("classification_status") as? String,
            documentType = c?.get("document_type") as? String,
            category = c?.get("category") as? String,
            classificationConfidence = c?.get("classification_confidence") as? Double,
            matchingConfidence = c?.get("matching_confidence") as? Double,
            suggestedClientId = suggestedClientId,
            suggestedClientName = nameOf(suggestedClientId),
            confidenceDecision = confidenceDecision,
            explanation = explanation,
            extracted = extracted,
            reviewStatus = queueRow?.get("status") as? String,
            reviewReason = queueRow?.get("review_reason") as? String,
            assignedClientId = assignedClientId,
            assignedClientName = nameOf(assignedClientId),
            finalClientId = finalClientId,
            finalClientName = nameOf(finalClientId),
            finalLocation = filingRow?.get("final_folder_path") as? String,
            filingStatus = filingRow?.get("status") as? String
        )
    }

    private fun ocrNullableInt(rs: java.sql.ResultSet, col: String): Int? {
        val v = rs.getInt(col); return if (rs.wasNull()) null else v
    }

    private fun ocrNullableDouble(rs: java.sql.ResultSet, col: String): Double? {
        val v = rs.getDouble(col); return if (rs.wasNull()) null else v
    }

    private fun parseOcrPages(raw: String?): List<OcrExtractionPage>? {
        if (raw.isNullOrBlank()) return null
        return ocrJson.readValue(
            raw, object : com.fasterxml.jackson.core.type.TypeReference<List<OcrExtractionPage>>() {}
        )
    }

    private fun parseMethodCounts(raw: String?): Map<String, Int>? {
        if (raw.isNullOrBlank()) return null
        return ocrJson.readValue(
            raw, object : com.fasterxml.jackson.core.type.TypeReference<Map<String, Int>>() {}
        )
    }

    /** Stream a specific document (latest version) from object storage.
     *  The caller closes the returned stream. */
    data class DocumentDownload(
        val originalName: String,
        val mimeType: String?,
        val sizeBytes: Long,
        val version: Int,
        val stream: java.io.InputStream
    )

    // Not read-only: records a `document.downloaded` audit event (an INSERT);
    // a read-only transaction made Postgres reject it (silent data loss).
    @Transactional
    fun download(documentId: UUID): DocumentDownload {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        require(doc.deletedAt == null) { "Document is in the recycle bin" }
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "read")
        val rawStream = wasabi.download(doc.storageKey)
        // Integrity gate: recompute SHA-256 over the bytes as they come back
        // from storage and compare with the checksum stored on the document
        // row. A corrupt/tampered object is rejected (409), never delivered.
        val bytes = rawStream.use { it.readAllBytes() }
        Sha256.verify(bytes, doc.sha256, "document $documentId v${doc.version}")
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_DOWNLOADED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "version" to doc.version),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return DocumentDownload(
            originalName = doc.originalName,
            mimeType = doc.mimeType,
            sizeBytes = doc.sizeBytes,
            version = doc.version,
            stream = bytes.inputStream()
        )
    }

    // ── Rename / move / duplicate ───────────────────────────────────────────

    @Transactional
    fun rename(documentId: UUID, request: RenameDocumentRequest): DocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val name = request.newName.trim().take(500)
        require(name.isNotEmpty()) { "Name must be non-empty" }

        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")

        val extension = doc.originalName.substringAfterLast('.', "")
        require(name.substringAfterLast('.', "").equals(extension, ignoreCase = true) &&
            name.substringBeforeLast('.').isNotBlank() && !name.endsWith('.')) {
            "Keep the original file extension when renaming a document."
        }

        // The V1 files table has no updated_at column — only deleted_at /
        // uploaded_at — so a rename touches the name only.
        jdbc.update(
            "UPDATE tenant_common.files SET original_name = :n WHERE id = :id AND tenant_id = :tid",
            mapOf("n" to name, "id" to documentId, "tid" to tenantId)
        )
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_RENAMED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "from" to doc.originalName, "to" to name),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return listSingle(documentId, tenantId)
    }

    @Transactional
    fun move(documentId: UUID, request: MoveDocumentRequest): DocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        // Folders belong to a client file; a General Inbox document has none,
        // so a client-file move is a clean 404 for it.
        val cfId = doc.clientFileId
            ?: throw NotFoundException("Move is not available for General Inbox documents")
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        // The destination folder must live in the document's OWN client file
        // (a folder from another client file is rejected, not mixed in) —
        // spec §8: cross-client move/copy is not allowed unless the policy
        // explicitly permits it, and the current policy does not.
        val targetFolder = request.folderId?.let { f ->
            resolveMoveTargetFolder(UUID.fromString(f), cfId, tenantId)
        }

        jdbc.update(
            "UPDATE tenant_common.files SET folder_id = :fid WHERE id = :id AND tenant_id = :tid AND deleted_at IS NULL",
            mapOf("fid" to targetFolder, "id" to documentId, "tid" to tenantId)
        )
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_MOVED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "to_folder" to targetFolder?.toString()),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return listSingle(documentId, tenantId)
    }

    /**
     * Resolve + validate a move/copy destination folder against a client file.
     * The folder must exist, be live, and belong to [clientFileId] (a folder
     * from another client file is rejected — spec §8 "a client's folders must
     * never be mixed with another client's folders").
     * Returns the folder id, or [IllegalArgumentException] when invalid.
     */
    private fun resolveMoveTargetFolder(folderId: UUID, clientFileId: UUID, tenantId: UUID): UUID {
        val found = jdbc.query(
            "SELECT id FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL",
            mapOf("id" to folderId, "cfid" to clientFileId, "tid" to tenantId)
        ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
        return found ?: throw IllegalArgumentException("Destination folder does not exist in this client file")
    }

    @Transactional
    fun duplicate(documentId: UUID, request: DuplicateDocumentRequest): DuplicateDocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        // A duplicate lands in a client file's tree; an inbox document has no
        // client file, so the copy surface is a clean 404 for it.
        val cfId = doc.clientFileId
            ?: throw NotFoundException("Duplicate is not available for General Inbox documents")
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        // Destination: the requested folder (must live in this client file) or
        // the source folder when none is given (legacy behaviour — copy stays
        // beside its original).
        val targetFolder = request.folderId?.let { f ->
            resolveMoveTargetFolder(UUID.fromString(f), cfId, tenantId)
        } ?: doc.folderId

        // An orphaned row (bytes missing from storage, e.g. uploaded before
        // object storage was configured) cannot be copied. Refuse with a 409
        // + a recovery hint instead of surfacing a raw 502 from storage.
        if (!wasabi.exists(doc.storageKey)) {
            throw ConflictException(
                "The source document's files are missing from storage, so it cannot be copied. " +
                    "Re-upload the document to recover it."
            )
        }

        val newId = UUID.randomUUID()
        val newKey = "$cfId/$newId-copy"
        try {
            wasabi.copyObject(doc.storageKey, newKey)
        } catch (e: Exception) {
            log.warn("copyObject failed; download+upload for duplicate of $documentId", e)
            val bytes = wasabi.download(doc.storageKey).readAllBytes()
            wasabi.upload(newKey, ByteArrayInputStream(bytes), bytes.size.toLong(), doc.mimeType ?: "application/octet-stream")
        }

        jdbc.update(
            """
            INSERT INTO tenant_common.files
              (id, tenant_id, firm_id, client_file_id, folder_id, filename, original_name,
               mime_type, size_bytes, sha256, storage_key, storage_backend, version, is_latest,
               uploaded_by, uploaded_at, status, is_starred,
               retention_until, retention_timezone)
            VALUES (:id, :tid, :fid, :cfid, :fid2, :fn, :on, :mime, :size, :sha, :key, 'wasabi',
                    1, TRUE, :actor, NOW(), :status, FALSE,
                    :retUntil, :retTz)
            """.trimIndent(),
            mapOf(
                "id" to newId, "tid" to tenantId, "fid" to firmId,
                "cfid" to cfId, "fid2" to targetFolder,
                "fn" to doc.filename, "on" to doc.originalName,
                "mime" to doc.mimeType, "size" to doc.sizeBytes, "sha" to doc.sha256,
                "key" to newKey, "actor" to UUID.fromString(userId),
                "status" to doc.status,
                "retUntil" to doc.retentionUntil?.let { java.sql.Timestamp.from(it) },
                "retTz" to doc.retentionTimezone
            )
        )
        jdbc.update(
            """
            INSERT INTO tenant_common.file_versions
              (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by, change_note)
            VALUES (gen_random_uuid(), :id, 1, :fn, :key, :size, :sha, :actor, 'Duplicated from ' || :src)
            """.trimIndent(),
            mapOf(
                "id" to newId, "fn" to doc.filename, "key" to newKey,
                "size" to doc.sizeBytes, "sha" to doc.sha256,
                "actor" to UUID.fromString(userId), "src" to documentId.toString()
            )
        )
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_DUPPLICATED,
            resourceType = "document",
            details = mapOf(
                "new_document_id" to newId.toString(),
                "source_document_id" to documentId.toString(),
                "to_folder" to targetFolder?.toString()
            ),
            actorUserId = userId,
            resourceId = newId.toString()
        )
        return DuplicateDocumentResponse(
            newDocumentId = newId.toString(),
            originalName = doc.originalName,
            version = 1
        )
    }

    // ── Recycle bin + retention (§7.4, §8) ───────────────────────────────────

    private data class DocRow(
        val id: UUID,
        /** NULL for General Inbox documents (Mode A: `client_file_id IS NULL`). */
        val clientFileId: UUID?,
        /** The owning firm (files.firm_id) — the inbox-ownership anchor. */
        val firmId: UUID,
        val folderId: UUID?, val filename: String,
        val originalName: String, val mimeType: String?, val sizeBytes: Long,
        val sha256: String?, val storageKey: String, val version: Int,
        val retentionUntil: Instant?,
        val retentionTimezone: String?,
        val isLatest: Boolean, val uploadedBy: UUID?, val uploadedAt: Instant,
        val deletedAt: Instant?,
        val status: String, val starred: Boolean
    )

    /** Build a full [DocumentResponse] from an in-memory row — no re-query.
     *  `clientFileId` is null for General Inbox documents. */
    private fun DocRow.toResponse(): DocumentResponse = DocumentResponse(
        id = id.toString(),
        clientFileId = clientFileId?.toString(),
        folderId = folderId?.toString(),
        filename = filename,
        originalName = originalName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        version = version,
        isLatest = isLatest,
        uploadedBy = uploadedBy?.toString(),
        uploadedAt = uploadedAt.toString(),
        deletedAt = deletedAt?.toString(),
        retentionUntil = retentionUntil?.toString(),
        status = status,
        starred = starred
    )

    private fun requireDoc(documentId: UUID, tenantId: UUID): DocRow {
        // Map-based RowMapper (the codebase convention) so the lookup stays
        // stub-able in unit tests; DocRow is built here from the map.
        val row = jdbc.query(
            """
            SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename, f.original_name,
                   f.mime_type,
                   f.size_bytes, f.sha256, f.storage_key, f.version, f.retention_until,
                   f.retention_timezone,
                   f.is_latest, f.uploaded_by, f.uploaded_at, f.deleted_at,
                   f.status, f.is_starred
            FROM tenant_common.files f
            WHERE f.id = :id AND f.tenant_id = :tid
            """.trimIndent(),
            mapOf("id" to documentId, "tid" to tenantId)
        ) { rs, _ ->
            mapOf(
                "id" to rs.getObject("id", UUID::class.java),
                "client_file_id" to rs.getObject("client_file_id", UUID::class.java),
                "firm_id" to rs.getObject("firm_id", UUID::class.java),
                "folder_id" to rs.getObject("folder_id", UUID::class.java),
                "filename" to rs.getString("filename"),
                "original_name" to rs.getString("original_name"),
                "mime_type" to rs.getString("mime_type"),
                "size_bytes" to rs.getLong("size_bytes"),
                "sha256" to rs.getString("sha256"),
                "storage_key" to rs.getString("storage_key"),
                "version" to rs.getInt("version"),
                "retention_until" to (rs.getTimestamp("retention_until")?.toInstant()),
                "retention_timezone" to rs.getString("retention_timezone"),
                "is_latest" to rs.getBoolean("is_latest"),
                "uploaded_by" to rs.getObject("uploaded_by", UUID::class.java),
                "uploaded_at" to rs.getTimestamp("uploaded_at").toInstant(),
                "deleted_at" to (rs.getTimestamp("deleted_at")?.toInstant()),
                "status" to (rs.getString("status") ?: "REQUESTED"),
                "is_starred" to rs.getBoolean("is_starred")
            )
        }.firstOrNull() ?: throw NotFoundException("Document not found")

        // General Inbox documents have `client_file_id IS NULL` (Mode A); the
        // firm column is the ownership anchor for them. Both come back null-safe.
        return DocRow(
            id = row["id"] as UUID,
            clientFileId = row["client_file_id"] as UUID?,
            firmId = row["firm_id"] as UUID,
            folderId = row["folder_id"] as UUID?,
            filename = row["filename"] as String,
            originalName = row["original_name"] as String,
            mimeType = row["mime_type"] as String?,
            sizeBytes = row["size_bytes"] as Long,
            sha256 = row["sha256"] as String?,
            storageKey = row["storage_key"] as String,
            version = row["version"] as Int,
            retentionUntil = row["retention_until"] as Instant?,
            retentionTimezone = row["retention_timezone"] as String?,
            isLatest = row["is_latest"] as Boolean,
            uploadedBy = row["uploaded_by"] as UUID?,
            uploadedAt = row["uploaded_at"] as Instant,
            deletedAt = row["deleted_at"] as Instant?,
            status = (row["status"] as String?) ?: "REQUESTED",
            starred = row["is_starred"] as Boolean? ?: false
        )
    }

    /**
     * General Inbox (Mode A) read authorization.
     *
     * A General Inbox document is firm storage: `files.client_file_id IS NULL`,
     * `upload_source = 'inbox'`. There is NO object-level client-file grant to
     * check — the boundary is the same as [ClientFileService.uploadInbox]:
     * an ACTIVE account + the caller's verified tenant/firm context (the RLS
     * `files`/`extraction_results` policies then scope every row to that tenant
     * and, via the client-file EXISTS clause, to this firm). Cross-firm and
     * cross-tenant access is impossible (a foreign document is invisible to
     * the caller's RLS-scoped queries → [NotFoundException]).
     *
     * Fails closed with [AccessDeniedException] when the caller is not an
     * authenticated, active, tenant/firm-bound principal.
     */
    private fun requireInboxAccess(doc: DocRow, userId: String, required: String) {
        if (userId.isBlank()) throw AccessDeniedException("Unauthenticated")
        if (!clientFileService.accountIsActive(userId)) {
            throw AccessDeniedException("Account is deactivated")
        }
        // Ownership: the document row (already tenant-scoped by RLS + the
        // `f.tenant_id = :tid` filter in [requireDoc]) must be THIS caller's
        // firm (files.firm_id = the bound firm). A tenant-bound, firm-mismatched
        // document is refused — no cross-firm reads within a tenant.
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        if (doc.firmId != firmId) {
            throw AccessDeniedException("Document does not belong to this firm")
        }
        // A General Inbox document has no client file, so there is no object-
        // level grant to check; the active-account + firm-ownership gates above
        // are the boundary (mirrors uploadInbox). An inbox row reaching here has
        // clientFileId null — enforceObjectGrant treats that as a no-op after
        // the active-account check.
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, required)
    }

    /** Build the [DocumentResponse] for a document from its full DB row (no re-query). */
    private fun listSingle(documentId: UUID, tenantId: UUID): DocumentResponse =
        requireDoc(documentId, tenantId).toResponse()

    /**
     * Soft delete → recycle bin. REFUSES when the document is under an active
     * retention (retention_until > now) — the record-keeping rule (§8) wins
     * over the delete. Restoring clears deleted_at.
     */
    @Transactional
    fun delete(clientFileId: UUID, documentId: UUID): RetentionResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")

        val now = Instant.now()
        val underRetention = doc.retentionUntil?.isAfter(now) == true
        if (underRetention) {
            throw ConflictException(
                "Document is under retention until ${doc.retentionUntil} — deletion is refused"
            )
        }

        // SQL-level guard (defense in depth): even if the in-memory check
        // above was made on a stale read, a document whose retention clock
        // is still running can never be soft-deleted — the UPDATE matches
        // zero rows and is refused.
        val rows = jdbc.update(
            """
            UPDATE tenant_common.files
               SET deleted_at = NOW(), is_latest = FALSE
             WHERE id = :id AND tenant_id = :tid
               AND (retention_until IS NULL OR retention_until <= NOW())
            """.trimIndent(),
            mapOf("id" to documentId, "tid" to tenantId)
        )
        if (rows == 0) {
            val until = doc.retentionUntil?.let { " until $it" } ?: ""
            throw ConflictException("Document is under retention$until — deletion is refused")
        }
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_DELETED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "original_name" to doc.originalName),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return RetentionResponse(
            documentId = documentId.toString(),
            retentionUntil = doc.retentionUntil?.toString() ?: "",
            retentionClass = "NONE",
            deletable = !underRetention
        )
    }

    /** Restore a soft-deleted document from the recycle bin. */
    @Transactional
    fun restore(clientFileId: UUID, documentId: UUID): DocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")

        val rows = jdbc.update(
            "UPDATE tenant_common.files SET deleted_at = NULL WHERE id = :id AND tenant_id = :tid",
            mapOf("id" to documentId, "tid" to tenantId)
        )
        if (rows == 0) throw NotFoundException("Document is not in the recycle bin")
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_RESTORED,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "original_name" to doc.originalName),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return listSingle(documentId, tenantId)
    }

    /** The firm's recycle bin: all soft-deleted documents in the client file. */
    @Transactional(readOnly = true)
    fun recycleBin(clientFileId: UUID): List<DocumentResponse> =
        list(clientFileId, includeDeleted = true).filter { it.deletedAt != null }

    /**
     * Firm-level (aggregate) recycle bin across every client file the caller
     * can read, paged + sorted. Read-only over the existing delete/restore/
     * retention data — it only SELECTs soft-deleted rows.
     *
     * "Deleted by" is derived from the audit chain, not a `files` column:
     * `document.deleted` records [AuditRecorder.record] carry the actor; the
     * latest event per document is the deleter. This keeps the existing
     * delete/restore/retention behaviour completely untouched.
     *
     * Permissions: the caller's accessible client files come from
     * [ClientFileService.list] (RBAC `client_file:read` + live-status gate +
     * object-level grants, FIRM_ADMIN "*" sees the whole firm), and every
     * row is additionally tenant-scoped (`f.tenant_id = :tid`).
     */
    @Transactional(readOnly = true)
    fun firmRecycleBin(page: Int, size: Int, sortBy: String, direction: String):
        RecycleBinPage {
        require(page >= 0) { "page must be >= 0" }
        require(size in 1..100) { "size must be in 1..100" }
        val dir = direction.uppercase().let { if (it == "ASC") "ASC" else "DESC" }
        val ord = when (sortBy) {
            "deletedDate" -> "f.deleted_at"
            "name" -> "lower(f.original_name)"
            "clientName" -> "lower(cl.name)"
            "deletedBy" -> "deleted_by_name"
            else -> throw IllegalArgumentException("Unsupported sortBy: $sortBy")
        }
        val tid = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)

        // The caller's accessible client files (RBAC + grants + status gate).
        // Empty set → an empty page, so the SQL below never runs without a filter.
        // (Bound as a UUID[] — f.client_file_id is a uuid column, and Postgres
        // has no `uuid = text` array operator, so a String[] fails with
        // "operator does not exist: uuid = character varying".)
        val cfUuids: Array<UUID> =
            clientFileService.list().map { UUID.fromString(it.id) }.toTypedArray()
        if (cfUuids.isEmpty()) {
            return RecycleBinPage(
                items = emptyList(), totalElements = 0, page = page, size = size,
                totalPages = 0, hasNext = false, hasPrevious = false
            )
        }

        // CTE #1: the latest document.deleted actor per soft-deleted document.
        // CTE #2: that actor's display name (first + last, else email).
        // CTE #3: the accessible, soft-deleted rows joined to their client +
        // client-file names; `deleted_by_name` is the derived column the
        // "deletedBy" sort orders on (stable NULLS LAST).
        val base = """
            WITH last_deletion AS (
                SELECT DISTINCT ON (ae.resource_id)
                       ae.resource_id AS doc_id,
                       ae.actor_user_id AS actor_id,
                       ae.occurred_at
                FROM tenant_common.audit_events ae
                WHERE ae.tenant_id = :tid AND ae.action = 'document.deleted'
                ORDER BY ae.resource_id, ae.occurred_at DESC
            ),
            deleter AS (
                SELECT ld.doc_id,
                       COALESCE(uc.first_name, uc.email) AS deleted_by_name
                FROM last_deletion ld
                LEFT JOIN tenant_common.users uc
                       ON uc.id = ld.actor_id AND uc.deleted_at IS NULL
            )
        """.trimIndent()

        val countSql = base + """
            SELECT count(*) AS total
            FROM tenant_common.files f
            JOIN tenant_common.client_files cf ON cf.id = f.client_file_id
            JOIN tenant_common.clients cl ON cl.id = cf.client_id
            WHERE f.deleted_at IS NOT NULL
              AND f.tenant_id = :tid
              AND f.client_file_id = ANY(:cfids)
        """.trimIndent()
        val total = jdbc.query(
            countSql,
            mapOf("tid" to tid, "cfids" to cfUuids)
        ) { rs, _ -> rs.getLong("total") }.single()

        val totalPages = if (total == 0L) 0 else
            ((total + size - 1) / size).toInt()
        val offset = page * size

        val pageSql = base + """
            SELECT f.id AS doc_id, f.client_file_id, f.original_name, f.mime_type,
                   f.size_bytes, f.version, f.deleted_at, f.retention_until,
                   cl.name AS client_name, cf.name AS client_file_name,
                   COALESCE(d.deleted_by_name, 'Unknown') AS deleted_by_name
            FROM tenant_common.files f
            JOIN tenant_common.client_files cf ON cf.id = f.client_file_id
            JOIN tenant_common.clients cl ON cl.id = cf.client_id
            LEFT JOIN deleter d ON d.doc_id = f.id
            WHERE f.deleted_at IS NOT NULL
              AND f.tenant_id = :tid
              AND f.client_file_id = ANY(:cfids)
            ORDER BY $ord $dir NULLS LAST, f.deleted_at DESC
            LIMIT :limit OFFSET :offset
        """.trimIndent()

        val items = jdbc.query(
            pageSql,
            mapOf(
                "tid" to tid,
                "cfids" to cfUuids,
                "limit" to size,
                "offset" to offset
            )
        ) { rs, _ ->
            RecycleBinItem(
                documentId = rs.getObject("doc_id", UUID::class.java).toString(),
                clientFileId = rs.getObject("client_file_id", UUID::class.java).toString(),
                originalName = rs.getString("original_name"),
                mimeType = rs.getString("mime_type"),
                sizeBytes = rs.getLong("size_bytes"),
                version = rs.getInt("version"),
                deletedAt = rs.getTimestamp("deleted_at").toInstant().toString(),
                clientName = rs.getString("client_name"),
                clientFileName = rs.getString("client_file_name"),
                deletedByName = rs.getString("deleted_by_name") ?: "Unknown",
                retentionUntil = rs.getTimestamp("retention_until")?.toInstant()?.toString()
            )
        }

        return RecycleBinPage(
            items = items,
            totalElements = total,
            page = page,
            size = size,
            totalPages = totalPages,
            hasNext = page < totalPages - 1,
            hasPrevious = page > 0
        )
    }

    /**
     * Firm-wide media listing for the Videos / Photos / Audio sections.
     *
     * These sections show media across the WHOLE firm workspace, not just
     * one client file — so they must re-appear after a page refresh from
     * the persisted `files` rows (never from transient frontend state).
     *
     * Re-uses the SAME `files` records Smart Drive lists; a single upload
     * therefore shows in its client folder AND in the matching media
     * section, with no duplicated rows. Access is scoped to the caller's
     * readable client files (RBAC + object-level grants + live-status gate,
     * via [ClientFileService.list]) and every row is tenant-scoped
     * (`f.tenant_id = :tid`), so no other firm/tenant's media is ever
     * returned.
     *
     * @param mediaType `video` | `image` | `audio` — selects the MIME
     *   family + extension set the rows are filtered on.
     */
    @Transactional(readOnly = true)
    fun firmMedia(mediaType: String): List<MediaDocument> {
        // (MIME prefix, extension set) per family. The extension fallback
        // catches uploads whose stored MIME fell back to octet-stream, so a
        // media file is never misclassified just because the browser sent
        // an empty content type.
        val family = when (mediaType.lowercase()) {
            "video" -> Pair("video/", listOf("mp4", "mov", "m4v", "webm"))
            "image" -> Pair("image/", listOf("png", "jpg", "jpeg", "gif", "tif", "tiff", "bmp", "webp", "heic", "heif"))
            "audio" -> Pair("audio/", listOf("mp3", "wav", "ogg", "oga", "m4a", "aac", "flac", "opus", "mid", "midi"))
            else -> throw IllegalArgumentException("Unsupported mediaType: $mediaType (expected video, image, audio)")
        }
        val (mimePrefix, extensions) = family
        val extPattern = "\\.(?:" + extensions.joinToString("|") + ")$"

        val tid = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        // f.client_file_id is a uuid column — bind a UUID[] (a String[] has no
        // `uuid = text` array operator in Postgres).
        val cfUuids: Array<UUID> =
            clientFileService.list().map { UUID.fromString(it.id) }.toTypedArray()
        if (cfUuids.isEmpty()) return emptyList()

        return jdbc.query(
            """
            SELECT f.id, f.client_file_id, cf.name AS client_file_name,
                   fd.path AS folder_path, f.original_name, f.mime_type,
                   f.size_bytes, f.version, f.uploaded_at
            FROM tenant_common.files f
            JOIN tenant_common.client_files cf ON cf.id = f.client_file_id
            LEFT JOIN tenant_common.folders fd ON fd.id = f.folder_id
            WHERE f.deleted_at IS NULL
              AND f.tenant_id = :tid
              AND f.client_file_id = ANY(:cfids)
              AND (f.mime_type ILIKE :mimePrefix OR f.original_name ~* :extPattern)
            ORDER BY f.uploaded_at DESC
            """.trimIndent(),
            mapOf(
                "tid" to tid,
                "cfids" to cfUuids,
                "mimePrefix" to mimePrefix,
                "extPattern" to extPattern
            )
        ) { rs, _ ->
            MediaDocument(
                documentId = rs.getObject("id", UUID::class.java).toString(),
                clientFileId = rs.getObject("client_file_id", UUID::class.java).toString(),
                clientFileName = rs.getString("client_file_name"),
                folderPath = rs.getString("folder_path"),
                originalName = rs.getString("original_name"),
                mimeType = rs.getString("mime_type"),
                sizeBytes = rs.getLong("size_bytes"),
                version = rs.getInt("version"),
                uploadedAt = rs.getTimestamp("uploaded_at").toInstant().toString()
            )
        }
    }

    /**
     * Firm-level "purge all": permanently delete every soft-deleted document
     * in the caller's accessible client files. Explicit staff purge bypasses
     * the recycle-bin recovery window, but items that are retention-protected
     * or whose client file lacks the caller's object-level WRITE grant are
     * SKIPPED, not forced.
     * The single-item [delete] / [restore] / [purge] / [setRetention]
     * behaviour is untouched; this is a batch over the same rules.
     */
    @Transactional
    fun purgeAll(request: RecycleBinBulkRequest = RecycleBinBulkRequest()): PurgeAllResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")

        // Same accessible-client-file boundary the firm bin lists use.
        // f.client_file_id is a uuid column — bind a UUID[] (a String[] has
        // no `uuid = text` array operator in Postgres).
        val cfUuids: Array<UUID> =
            clientFileService.list().map { UUID.fromString(it.id) }.toTypedArray()
        if (cfUuids.isEmpty()) return PurgeAllResponse(0, 0, 0, 0)

        // An explicit selection scopes the batch; retention + write-grant
        // gates below still run, so a check in the UI can't force a row the
        // caller may not act on.
        val idsFilter = if (request.documentIds.isEmpty()) "" else """
              AND f.id = ANY(:ids)""".trimIndent()
        val binRows = jdbc.query(
            """
            SELECT f.id, f.client_file_id, f.storage_key, f.retention_until
            FROM tenant_common.files f
            WHERE f.deleted_at IS NOT NULL
              AND f.tenant_id = :tid
              AND f.client_file_id = ANY(:cfids)$idsFilter
            """.trimIndent(),
            paramsFor(cfUuids, tenantId, request.documentIds)
        ) { rs, _ ->
            mapOf(
                "id" to rs.getObject("id", UUID::class.java),
                "client_file_id" to rs.getObject("client_file_id", UUID::class.java),
                "storage_key" to rs.getString("storage_key"),
                "retention_until" to (rs.getTimestamp("retention_until")?.toInstant())
            )
        }

        val now = Instant.now()
        var skippedNoWriteAccess = 0
        var skippedRetention = 0
        val purgable = mutableListOf<UUID>()

        for (row in binRows) {
            // These rows are always in a client file (`client_file_id = ANY(:cfids)`
            // above never yields NULL); read null-safe anyway so a widened query
            // can't 500 the batch.
            val cfId = row["client_file_id"] as UUID?
            val docId = row["id"] as UUID
            when {
                cfId == null || !clientFileService.canAccess(cfId, userId, "write") -> skippedNoWriteAccess++
                (row["retention_until"] as Instant?)?.isAfter(now) == true -> skippedRetention++
                else -> purgable.add(docId)
            }
        }
        if (purgable.isEmpty()) {
            return PurgeAllResponse(0, skippedRetention, skippedNoWriteAccess, 0)
        }

        // Wipe the storage objects of every version (current + historical)
        // of the purged documents — mirrors the single-item purge cleanup.
        val versionKeys = jdbc.query(
            "SELECT storage_key FROM tenant_common.file_versions WHERE file_id = ANY(:ids)",
            mapOf("ids" to purgable.toTypedArray())
        ) { rs, _ -> rs.getString("storage_key") }
        val storageKeys = versionKeys.toMutableList()
        binRows.filter { (it["id"] as UUID) in purgable.toSet() }
            .forEach { (it["storage_key"] as? String)?.let { key -> storageKeys.add(key) } }
        storageKeys.filterNotNull().distinct().forEach(wasabi::delete)

        // Keep task / share-link history valid while removing references.
        val purgeIds = purgable.toTypedArray()
        jdbc.update(
            "UPDATE tenant_common.tasks SET document_id = NULL WHERE document_id = ANY(:ids) AND tenant_id = :tid",
            mapOf("ids" to purgeIds, "tid" to tenantId)
        )
        jdbc.update(
            """
            UPDATE tenant_common.share_links
               SET file_id = NULL, revoked_at = COALESCE(revoked_at, NOW())
             WHERE file_id = ANY(:ids) AND tenant_id = :tid
            """.trimIndent(),
            mapOf("ids" to purgeIds, "tid" to tenantId)
        )
        jdbc.update("DELETE FROM tenant_common.file_versions WHERE file_id = ANY(:ids)", mapOf("ids" to purgeIds))
        val deletedRows = jdbc.update(
            """
            DELETE FROM tenant_common.files
            WHERE id = ANY(:ids) AND tenant_id = :tid
              AND deleted_at IS NOT NULL
              AND client_file_id = ANY(:cfids)
              AND (retention_until IS NULL OR retention_until <= NOW())
            """.trimIndent(),
            mapOf("ids" to purgeIds, "tid" to tenantId, "cfids" to cfUuids)
        )

        audit.record(
            action = "document.recycle_bin_purged_all",
            resourceType = "document",
            details = mapOf(
                "purged" to deletedRows,
                "purged_document_ids" to purgable.map { it.toString() },
                "skipped_retention" to skippedRetention,
                "skipped_no_write_access" to skippedNoWriteAccess,
                "skipped_recovery_window" to 0
            ),
            actorUserId = userId
        )
        return PurgeAllResponse(
            purged = deletedRows,
            skippedRetention = skippedRetention,
            skippedNoWriteAccess = skippedNoWriteAccess,
            skippedRecoveryWindow = 0
        )
    }

    /**
     * Firm-level "restore all" (the recycle-bin head "Restore all" action):
     * restores every soft-deleted document in the caller's accessible
     * client files that the single-item [restore] would allow. Skipped
     * (never forced), mirroring [purgeAll]:
     *  - retention-protected (`retention_until` in the future) → skip
     *  - client file without the caller's object-level WRITE grant → skip
     * An explicit [request.documentIds] selection scopes the batch to that
     * set; the skip gates above still run for every row.
     */
    @Transactional
    fun restoreAll(request: RecycleBinBulkRequest = RecycleBinBulkRequest()): RestoreAllResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")

        val cfUuids: Array<UUID> =
            clientFileService.list().map { UUID.fromString(it.id) }.toTypedArray()
        if (cfUuids.isEmpty()) return RestoreAllResponse(0, 0, 0)

        val idsFilter = if (request.documentIds.isEmpty()) "" else """
              AND f.id = ANY(:ids)""".trimIndent()
        val binRows = jdbc.query(
            """
            SELECT f.id, f.client_file_id, f.retention_until
            FROM tenant_common.files f
            WHERE f.deleted_at IS NOT NULL
              AND f.tenant_id = :tid
              AND f.client_file_id = ANY(:cfids)$idsFilter
            """.trimIndent(),
            paramsFor(cfUuids, tenantId, request.documentIds)
        ) { rs, _ ->
            mapOf(
                "id" to rs.getObject("id", UUID::class.java),
                "client_file_id" to rs.getObject("client_file_id", UUID::class.java),
                "retention_until" to (rs.getTimestamp("retention_until")?.toInstant())
            )
        }

        val now = Instant.now()
        var skippedNoWriteAccess = 0
        var skippedRetention = 0
        val restorable = mutableListOf<UUID>()
        for (row in binRows) {
            // Rows are always in a client file (`client_file_id = ANY(:cfids)`
            // above never yields NULL); read null-safe anyway.
            val cfId = row["client_file_id"] as UUID?
            val docId = row["id"] as UUID
            when {
                cfId == null || !clientFileService.canAccess(cfId, userId, "write") -> skippedNoWriteAccess++
                (row["retention_until"] as Instant?)?.isAfter(now) == true -> skippedRetention++
                else -> restorable.add(docId)
            }
        }
        if (restorable.isEmpty()) {
            return RestoreAllResponse(0, skippedRetention, skippedNoWriteAccess)
        }

        // Clear the soft-delete flag — the same UPDATE the single-item
        // [restore] runs, batched. Versioning / folder associations are
        // untouched (a restore never re-flags a row as latest).
        val restoredRows = jdbc.update(
            """
            UPDATE tenant_common.files
               SET deleted_at = NULL
             WHERE id = ANY(:ids) AND tenant_id = :tid
               AND client_file_id = ANY(:cfids)
               AND deleted_at IS NOT NULL
             """.trimIndent(),
            mapOf(
                "ids" to restorable.toTypedArray(),
                "tid" to tenantId,
                "cfids" to cfUuids
            )
        )

        audit.record(
            action = "document.recycle_bin_restored_all",
            resourceType = "document",
            details = mapOf(
                "restored" to restoredRows,
                "restored_document_ids" to restorable.map { it.toString() },
                "skipped_retention" to skippedRetention,
                "skipped_no_write_access" to skippedNoWriteAccess
            ),
            actorUserId = userId
        )
        return RestoreAllResponse(
            restored = restoredRows,
            skippedRetention = skippedRetention,
            skippedNoWriteAccess = skippedNoWriteAccess
        )
    }

    /**
     * The shared parameter map for the two firm-batch recycle-bin queries:
     * `:cfids` is always the caller's accessible client files (as a UUID[]
     * — a String[] has no `uuid = text` array operator in Postgres), and
     * `:ids` is present only when a selection was supplied.
     */
    private fun paramsFor(cfUuids: Array<UUID>, tenantId: UUID, documentIds: List<String>): Map<String, Any> {
        val base = mapOf("cfids" to cfUuids, "tid" to tenantId)
        if (documentIds.isEmpty()) return base
        // A selection is also bound as a UUID[] (f.id is a uuid column).
        return base + ("ids" to documentIds.map { UUID.fromString(it) }.toTypedArray())
    }

    /**
     * Set retention on a document (legal hold / 7-year accounting). The
     * retention clock blocks deletion until the timestamp passes.
     */
    @Transactional
    fun setRetention(documentId: UUID, request: SetRetentionRequest): RetentionResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")

        val until = Instant.parse(request.retentionUntil)
        require(until.isAfter(Instant.now())) { "retentionUntil must be in the future" }
        require(request.retentionClass.isNotBlank()) { "retentionClass must be non-empty" }
        // Record the IANA zone the expiry was entered in (nullable: pre-timezone
        // calls send none). Validate it parses so a typo can't poison the stored
        // zone the UI later re-displays the expiry in. (We store the caller's
        // string verbatim, not the normalized id, so valid aliases are kept.)
        val tz = request.retentionTimezone?.trim()?.ifEmpty { null }
        tz?.let { require(runCatching { java.time.ZoneId.of(it) }.isSuccess) { "retentionTimezone is not a valid IANA zone: $it" } }

        jdbc.update(
            "UPDATE tenant_common.files SET retention_until = :until, retention_class = :cls, retention_timezone = :tz WHERE id = :id AND tenant_id = :tid",
            mapOf(
                "until" to java.sql.Timestamp.from(until),
                "cls" to request.retentionClass,
                "tz" to tz,
                "id" to documentId,
                "tid" to tenantId
            )
        )
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_RETENTION_SET,
            resourceType = "document",
            details = mapOf(
                "document_id" to documentId.toString(),
                "retention_class" to request.retentionClass,
                "retention_until" to until.toString(),
                "retention_timezone" to (tz ?: "")
            ),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return RetentionResponse(
            documentId = documentId.toString(),
            retentionUntil = until.toString(),
            retentionClass = request.retentionClass,
            deletable = false,
            retentionTimezone = tz
        )
    }

    /** Clear retention (lift the delete-refusal). */
    @Transactional
    fun clearRetention(documentId: UUID): RetentionResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")

        jdbc.update(
            "UPDATE tenant_common.files SET retention_until = NULL, retention_class = NULL, retention_timezone = NULL WHERE id = :id AND tenant_id = :tid",
            mapOf("id" to documentId, "tid" to tenantId)
        )
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_RETENTION_SET,
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "cleared" to true),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return RetentionResponse(
            documentId = documentId.toString(),
            retentionUntil = "",
            retentionClass = "NONE",
            deletable = true
        )
    }

    // ── Drive v2 (V28): status strip, favourites, bulk ops, storage, disposal ──

    /** The document status strip (§7.2): advance a document through
     *  REQUESTED → RECEIVED → SIGNED → LOCKED → PAID → ARCHIVED. */
    @Transactional
    fun setDocumentStatus(documentId: UUID, status: String): DocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")
        val valid = setOf("REQUESTED", "RECEIVED", "SIGNED", "LOCKED", "PAID", "ARCHIVED")
        val s = status.uppercase()
        require(s in valid) { "Unknown document status '$status'" }
        jdbc.update(
            "UPDATE tenant_common.files SET status = :s WHERE id = :id AND tenant_id = :tid",
            mapOf("s" to s, "id" to documentId, "tid" to tenantId)
        )
        audit.record(
            action = "document.status_changed",
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "from" to doc.status, "to" to s),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return listSingle(documentId, tenantId)
    }

    /** Star / unstar a document (Favourites, §7.2). */
    @Transactional
    fun toggleStar(documentId: UUID): DocumentResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")
        val nowStarred = !doc.starred
        jdbc.update(
            "UPDATE tenant_common.files SET is_starred = :starred WHERE id = :id AND tenant_id = :tid",
            mapOf("starred" to nowStarred, "id" to documentId, "tid" to tenantId)
        )
        audit.record(
            action = "document.star_toggled",
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "starred" to nowStarred),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return listSingle(documentId, tenantId)
    }

    /** Bulk move: move many documents into one folder (or the root). */
    @Transactional
    fun bulkMove(clientFileId: UUID, documentIds: List<UUID>, targetFolderId: UUID?): Int {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        // Target folder must exist in THIS client file (or be root/null). A
        // folder from another client file is rejected (spec §8 — no
        // cross-client destinations).
        val target = targetFolderId?.let { resolveMoveTargetFolder(it, cfId, tenantId) }

        var moved = 0
        for (docId in documentIds.distinct()) {
            val doc = requireDoc(docId, tenantId)
            if (doc.clientFileId != cfId) continue // never move across client files
            jdbc.update(
                "UPDATE tenant_common.files SET folder_id = :fid WHERE id = :id AND tenant_id = :tid AND deleted_at IS NULL",
                mapOf("fid" to target, "id" to docId, "tid" to tenantId)
            )
            moved++
        }
        if (moved > 0) {
            audit.record(
                action = AuditRecorder.Actions.DOCUMENT_MOVED,
                resourceType = "document",
                details = mapOf("bulk" to true, "count" to moved, "to_folder" to target?.toString()),
                actorUserId = userId,
                resourceId = cfId.toString()
            )
        }
        return moved
    }

    /** Bulk soft-delete: move many documents to the recycle bin. Documents
     *  under active retention are skipped (retention wins) and reported. */
    @Transactional
    fun bulkDelete(clientFileId: UUID, documentIds: List<UUID>): com.haawks.core.dto.BulkResult {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        var deleted = 0
        val skipped = mutableListOf<String>()
        val now = Instant.now()
        for (docId in documentIds.distinct()) {
            val doc = requireDoc(docId, tenantId)
            if (doc.clientFileId != cfId) { skipped += docId.toString(); continue }
            if (doc.deletedAt != null) { skipped += docId.toString(); continue }
            if (doc.retentionUntil?.isAfter(now) == true) { skipped += docId.toString(); continue }
            jdbc.update(
                "UPDATE tenant_common.files SET deleted_at = NOW(), is_latest = FALSE WHERE id = :id AND tenant_id = :tid",
                mapOf("id" to docId, "tid" to tenantId)
            )
            deleted++
        }
        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_DELETED,
            resourceType = "document",
            details = mapOf("bulk" to true, "deleted" to deleted, "skipped" to skipped),
            actorUserId = userId,
            resourceId = cfId.toString()
        )
        return com.haawks.core.dto.BulkResult(affected = deleted, skipped = skipped)
    }

    /**
     * Bulk copy: duplicate many documents into a target folder. Documents
     * whose source object is missing from storage (or that belong to another
     * client file) are SKIPPED, not fatal — the healthy ones are copied and
     * the skips are reported (spec §8: retain/hold-protected or broken items
     * never block the rest of the batch).
     */
    @Transactional
    fun bulkCopy(
        clientFileId: UUID,
        documentIds: List<UUID>,
        targetFolderId: UUID?
    ): com.haawks.core.dto.BulkResult {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        // Validate the destination up-front (once, not per-document): it must
        // exist and belong to THIS client file (spec §8 — no cross-client copy
        // destinations).
        val target = targetFolderId?.let { resolveMoveTargetFolder(it, cfId, tenantId) }
        var copied = 0
        val skipped = mutableListOf<String>()
        for (srcId in documentIds.distinct()) {
            val doc = requireDoc(srcId, tenantId)
            if (doc.clientFileId != cfId) {
                skipped += "not in this client file"
                continue
            }
            // Orphaned row: the source bytes are gone from storage. Skip it
            // (a copy with no source is impossible) instead of 502-ing the batch.
            if (!wasabi.exists(doc.storageKey)) {
                skipped += "missing source file"
                continue
            }
            val newId = UUID.randomUUID()
            val newKey = "${cfId}/$newId-copy"
            try {
                wasabi.copyObject(doc.storageKey, newKey)
            } catch (e: Exception) {
                log.warn("copyObject failed; download+upload for bulk copy of $srcId", e)
                val bytes = wasabi.download(doc.storageKey).readAllBytes()
                wasabi.upload(newKey, ByteArrayInputStream(bytes), bytes.size.toLong(), doc.mimeType ?: "application/octet-stream")
            }
            jdbc.update(
                """
                INSERT INTO tenant_common.files
                  (id, tenant_id, firm_id, client_file_id, folder_id, filename, original_name,
                   mime_type, size_bytes, sha256, storage_key, storage_backend, version, is_latest,
                   uploaded_by, uploaded_at, status, is_starred,
                   retention_until, retention_timezone)
                VALUES (:id, :tid, :fid, :cfid, :tfd, :fn, :on, :mime, :size, :sha, :key, 'wasabi',
                        1, TRUE, :actor, NOW(), :status, FALSE,
                        :retUntil, :retTz)
                """.trimIndent(),
                mapOf(
                    "id" to newId, "tid" to tenantId, "fid" to firmId, "cfid" to cfId,
                    "tfd" to target, "fn" to doc.filename, "on" to doc.originalName,
                    "mime" to doc.mimeType, "size" to doc.sizeBytes, "sha" to doc.sha256,
                    "key" to newKey, "actor" to (doc.uploadedBy ?: UUID.fromString(userId)),
                    "status" to doc.status,
                    "retUntil" to doc.retentionUntil?.let { java.sql.Timestamp.from(it) },
                    "retTz" to doc.retentionTimezone
                )
            )
            jdbc.update(
                """
                INSERT INTO tenant_common.file_versions
                  (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by, change_note)
                VALUES (gen_random_uuid(), :id, 1, :fn, :key, :size, :sha, :actor, 'Copied from ' || :src)
                """.trimIndent(),
                mapOf(
                    "id" to newId, "fn" to doc.filename, "key" to newKey,
                    "size" to doc.sizeBytes, "sha" to doc.sha256,
                    "actor" to (doc.uploadedBy ?: UUID.fromString(userId)), "src" to srcId.toString()
                )
            )
            copied++
        }
        if (copied > 0 || skipped.isNotEmpty()) {
            audit.record(
                action = AuditRecorder.Actions.DOCUMENT_DUPPLICATED,
                resourceType = "document",
                details = mapOf(
                    "bulk" to true,
                    "count" to copied,
                    "to_folder" to target?.toString(),
                    "skipped" to skipped.size
                ),
                actorUserId = userId,
                resourceId = cfId.toString()
            )
        }
        return com.haawks.core.dto.BulkResult(affected = copied, skipped = skipped)
    }

    /** Storage usage for a client file + the firm quota (dashboard panel, §5). */
    data class StorageUsage(val usedBytes: Long, val documentCount: Int, val quotaBytes: Long)

    @Transactional(readOnly = true)
    fun storageUsage(clientFileId: UUID): StorageUsage {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val cfId = clientFileService.resolveClientFile(clientFileId)
        // V30: object-level grant check — usage stats of a client file are
        // firm-wide data and must not leak to a caller without a grant on it.
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        clientFileService.enforceObjectGrant(cfId, userId, "read")
        val row = jdbc.query(
            """
            SELECT COALESCE(SUM(size_bytes),0) AS used, COUNT(*) AS n
            FROM tenant_common.files
            WHERE client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("cfid" to cfId, "tid" to tenantId)
        ) { rs, _ -> mapOf("used" to rs.getLong("used"), "n" to rs.getInt("n")) }.first()
        val quota = jdbc.query(
            "SELECT storage_quota_bytes FROM tenant_common.firms WHERE id = :fid",
            mapOf("fid" to firmId)
        ) { rs, _ -> rs.getLong("storage_quota_bytes") }.firstOrNull() ?: 0L
        return StorageUsage(row["used"] as Long, row["n"] as Int, quota)
    }

    /** A deletion/disposal certificate (§8): proof a document's bytes were
     *  permanently removed. Written to the RLS-scoped deletion_log (whose
     *  certificate_pem column carries the record) and returned to the caller. */
    @Transactional
    fun issueDeletionCertificate(clientFileId: UUID, documentId: UUID): com.haawks.core.dto.DeletionCertificate {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val doc = requireDoc(documentId, tenantId)
        // V30: the certificate is issued on the path's client file — verify
        // the document belongs to it (same guard as [purge]) and enforce the
        // caller's write grant on that file (this op writes a legal-evidence
        // row, so it holds to the write tier even though the doc is already
        // recycled).
        if (doc.clientFileId != clientFileId) {
            throw NotFoundException("Document not found in this client file")
        }
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")
        require(doc.deletedAt != null) { "Document is not in the recycle bin" }
        val certificateId = UUID.randomUUID().toString()
        val now = Instant.now()
        val certificate = """
            DELETION CERTIFICATE
            Document     : ${doc.originalName} (${documentId})
            SHA-256      : ${doc.sha256 ?: "n/a"}
            Size         : ${doc.sizeBytes} bytes
            Tenant       : $tenantId
            Firm         : $firmId
            Purged at    : $now
            Certificate  : $certificateId
        """.trimIndent()
        jdbc.update(
            """
            INSERT INTO tenant_common.deletion_log
              (id, tenant_id, firm_id, actor_user_id, target_type, target_id, reason, hash_chain, certificate_pem, performed_at)
            VALUES (gen_random_uuid(), :tid, :fid, :actor, 'document', :target,
                    'manual disposal', :hash, :cert, NOW())
            """.trimIndent(),
            mapOf(
                "tid" to tenantId, "fid" to firmId, "actor" to userId,
                "target" to documentId, "hash" to certificateId, "cert" to certificate
            )
        )
        audit.record(
            action = "document.disposal_certified",
            resourceType = "document",
            details = mapOf("document_id" to documentId.toString(), "certificate" to certificateId),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return com.haawks.core.dto.DeletionCertificate(
            documentId = documentId.toString(),
            originalName = doc.originalName,
            sha256 = doc.sha256,
            sizeBytes = doc.sizeBytes,
            purgedAt = now.toString(),
            storageObjectsPurged = 0,
            certificateId = certificateId
        )
    }

    /** Disposal-eligible date automation (§8): when a document with no active
     *  retention becomes eligible for disposal = now + firm recovery window. */
    @Transactional(readOnly = true)
    fun disposalEligibleDate(clientFileId: UUID, documentId: UUID): java.time.Instant? {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val doc = requireDoc(documentId, tenantId)
        // V30: validate the document against the path's client file and
        // enforce the caller's read grant on that file (was existence-only,
        // with no caller check at all).
        if (doc.clientFileId != clientFileId) {
            throw NotFoundException("Document not found in this client file")
        }
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "read")
        if (doc.retentionUntil != null) return null // under retention → not yet
        val recoveryDays = jdbc.query(
            "SELECT recycle_bin_recovery_days FROM tenant_common.firms WHERE id = " +
                "SELECT firm_id FROM tenant_common.files WHERE id = :id",
            mapOf("id" to documentId)
        ) { rs, _ -> rs.getInt("recycle_bin_recovery_days") }.firstOrNull() ?: 30
        return Instant.now().plus(recoveryDays.toLong(), java.time.temporal.ChronoUnit.DAYS)
    }

    /** Permanently purge a recycle-bin item unless it is under active retention. */
    @Transactional
    fun purge(clientFileId: UUID, documentId: UUID): RetentionResponse {
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")

        val doc = requireDoc(documentId, tenantId)
        if (doc.clientFileId != clientFileId) {
            throw NotFoundException("Document not found in this client file")
        }
        clientFileService.enforceObjectGrant(doc.clientFileId, userId, "write")
        if (doc.retentionUntil?.isAfter(Instant.now()) == true) {
            throw ConflictException("Document is under retention until ${doc.retentionUntil} — purge is refused")
        }
        if (doc.deletedAt == null) {
            throw ConflictException("Document is not in the recycle bin")
        }
        // A staff-initiated purge is immediate; active retention still refuses
        // deletion above and is rechecked in the guarded DELETE below.

        val params = mapOf("id" to documentId, "tid" to tenantId)
        val versionStorageKeys = jdbc.query(
            "SELECT storage_key FROM tenant_common.file_versions WHERE file_id = :id",
            params
        ) { rs, _ -> rs.getString("storage_key") }
        (versionStorageKeys + doc.storageKey).distinct().forEach(wasabi::delete)

        // Keep task/share-link history valid while removing references to the purged document.
        jdbc.update(
            "UPDATE tenant_common.tasks SET document_id = NULL WHERE document_id = :id AND tenant_id = :tid",
            params
        )
        jdbc.update(
            """
            UPDATE tenant_common.share_links
            SET file_id = NULL, revoked_at = COALESCE(revoked_at, NOW())
            WHERE file_id = :id AND tenant_id = :tid
            """.trimIndent(),
            params
        )
        jdbc.update(
            "DELETE FROM tenant_common.file_versions WHERE file_id = :id",
            mapOf("id" to documentId)
        )
        val deletedRows = jdbc.update(
            """
            DELETE FROM tenant_common.files
            WHERE id = :id AND tenant_id = :tid AND deleted_at IS NOT NULL
              AND (retention_until IS NULL OR retention_until <= NOW())
            """.trimIndent(),
            params
        )
        if (deletedRows == 0) {
            // Either not in the recycle bin OR retention-protected at this
            // moment — refuse either way (the in-memory check above already
            // covers the common case; the SQL guard closes the race).
            // A matching row ⇒ the document is still retention-held ⇒ refuse
            // with 409, not a 404 (a genuine missing/non-recycled row has no
            // matching row and falls through to the 404).
            val stillHeld = jdbc.query(
                "SELECT 1 FROM tenant_common.files WHERE id = :id AND tenant_id = :tid AND retention_until > NOW() AND deleted_at IS NOT NULL",
                params
            ) { rs, _ -> rs.next() }.isNotEmpty()
            throw if (stillHeld) {
                ConflictException("Document is under retention — purge is refused")
            } else {
                NotFoundException("Document is not in the recycle bin")
            }
        }

        audit.record(
            action = AuditRecorder.Actions.DOCUMENT_DELETED,
            resourceType = "document",
            details = mapOf(
                "document_id" to documentId.toString(),
                "purged" to true,
                "storage_objects_purged" to (versionStorageKeys + doc.storageKey).distinct().size
            ),
            actorUserId = userId,
            resourceId = documentId.toString()
        )
        return RetentionResponse(
            documentId = documentId.toString(),
            retentionUntil = doc.retentionUntil?.toString() ?: "",
            retentionClass = "PURGED",
            deletable = false
        )
    }
}
