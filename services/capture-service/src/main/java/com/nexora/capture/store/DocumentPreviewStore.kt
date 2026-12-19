package com.nexora.capture.store

import com.nexora.capture.storage.DocumentStorage
import com.nexora.capture.storage.DocumentTooLargeException
import com.nexora.shared.tenant.TenantContext
import org.springframework.dao.EmptyResultDataAccessException
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant

/**
 * Read-only access to a document's ORIGINAL bytes + file row for the
 * review-queue preview surface (Phase 5, §5-A "original document preview").
 *
 * This is deliberately a CAPTURE-SERVICE path, not a core-app one: the live
 * review queue holds GENERAL-INBOX documents (`files.client_file_id` is
 * NULL, V32), and core-app's preview reads are bound to a client-file grant
 * matrix (`enforceObjectGrant`) that has no inbox surface. Here the access
 * model is the one the inbox storage already uses — FIRM STORAGE with
 * role-level capabilities, no object-level grant — so the caller's
 * capability is enforced ONE LEVEL UP, by [com.nexora.capture.review.
 * ReviewAuthorization] (the same read caps that gate the whole staff
 * facade), and this store adds the tenant+firm row scoping + the
 * PostgreSQL RLS second layer on top. It reads `files` read-only and pulls
 * bytes through the existing [DocumentStorage] (size-capped) — it never
 * writes and never touches `client_files` grants.
 */
class DocumentPreviewStore(
    private val jdbc: NamedParameterJdbcTemplate,
    private val storage: DocumentStorage
) {
    /**
     * The document's original-bytes source row, scoped to the acting
     * (tenant, firm). `null` ⇒ not a live document of this firm (cross-
     * firm / deleted / unknown ids all fail closed to nothing).
     */
    fun documentInfo(documentId: String, firmId: String): FileRow? {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        return try {
            val row = jdbc.queryForMap(
                "SELECT mime_type, size_bytes, storage_key, original_name, uploaded_at, client_file_id " +
                    "FROM tenant_common.files " +
                    "WHERE id = :documentId AND tenant_id = :tenantId AND firm_id = :firmId " +
                    "AND deleted_at IS NULL",
                params
            )
            FileRow(
                mimeType = row["mime_type"] as String?,
                sizeBytes = (row["size_bytes"] as? Number)?.toLong() ?: 0L,
                storageKey = row["storage_key"] as String,
                originalName = row["original_name"] as String?,
                uploadedAt = (row["uploaded_at"] as? java.sql.Timestamp)?.toInstant(),
                clientFileId = row["client_file_id"]?.toString()
            )
        } catch (_: EmptyResultDataAccessException) {
            null
        }
    }

    /**
     * The document's ORIGINAL BYTES for the inline preview. The size cap is
     * the one [DocumentStorage] already enforces (head-first, so an
     * oversized object never streams). A missing object (deleted upstream)
     * returns `null` — the caller renders a "source unavailable" state
     * rather than failing the whole review screen.
     *
     * @throws DocumentTooLargeException the object exceeds the storage cap
     * @throws com.nexora.capture.store.UnknownDocumentException no live
     *   document row for this (tenant, firm, id) — a 404, not a 500
     */
    fun previewBytes(documentId: String, firmId: String): Pair<FileRow, ByteArray> {
        val info = documentInfo(documentId, firmId)
            ?: throw UnknownDocumentException(documentId)
        val bytes = storage.fetch(info.storageKey)
            ?: throw DocumentUnavailableException(documentId)
        return info to bytes
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "DocumentPreviewStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** The file row's preview-relevant fields (all tenant/firm scoped). */
    data class FileRow(
        val mimeType: String?,
        val sizeBytes: Long,
        val storageKey: String,
        val originalName: String?,
        val uploadedAt: Instant?,
        /** NULL for general-inbox documents (V32) — the preview surface. */
        val clientFileId: String?
    )
}

/** No live document row for this (tenant, firm, id) — 404 at the facade. */
class UnknownDocumentException(documentId: String) :
    NoSuchElementException("no document $documentId in the acting firm")

/** The source object is gone from storage (or storage is unconfigured). */
class DocumentUnavailableException(documentId: String) :
    IllegalStateException("preview source unavailable for document $documentId")
