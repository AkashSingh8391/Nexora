package com.nexora.capture.store

import com.nexora.capture.domain.DocumentMetadata
import com.nexora.capture.domain.ExtractionProvenance
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.shared.tenant.TenantContext
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * JDBC persistence for [MetadataRow] rows in
 * `tenant_common.document_metadata` — one row per (tenant, document),
 * latest-wins on re-OCR.
 *
 * Portability: plain SQL only (no `ON CONFLICT`, no `RETURNING`) so the same
 * code runs on PostgreSQL and H2-in-PostgreSQL-mode. The idempotent refresh is
 * a plain `INSERT` under UNIQUE(tenant_id, document_id); a concurrent or
 * replayed occurrence violates the constraint (SQLState 23505 on BOTH
 * backends — the portable duplicate signal, exactly as in
 * [ProcessingJobStore]) and the store re-reads the row to refresh it
 * instead of failing.
 *
 * Every read/write is scoped by the acting [TenantContext] AND the
 * `tenant_id`/`firm_id` columns; on PostgreSQL RLS (ENABLE + FORCE) is the
 * independent second layer, so a bug that forgets the WHERE clause returns
 * zero rows instead of leaking another tenant's metadata (fail-closed).
 */
class DocumentMetadataStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<MetadataRow> =
        RowMapper { rs, _ ->
            MetadataRow(
                documentId = rs.getString("document_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                documentVersion = rs.getInt("document_version"),
                ocrEventId = rs.getString("ocr_event_id"),
                status = MetadataExtractionStatus.valueOf(rs.getString("status")),
                errors = rs.getString("errors"),
                metadataJson = rs.getString("metadata"),
                provenanceJson = rs.getString("provenance"),
                textSha256 = rs.getString("text_sha256"),
                extractedAt = rs.getTimestamp("extracted_at")?.toInstant(),
                updatedAt = rs.getTimestamp("updated_at")?.toInstant()
            )
        }

    /**
     * Idempotent per (document, version): first occurrence inserts; a replayed
     * or concurrently-arrived occurrence for the same document hits
     * UNIQUE(tenant_id, document_id) and the row is refreshed in place
     * (latest-wins, `updated_at` bumped). No duplicate records (§6).
     */
    fun upsertExtraction(
        documentId: String,
        tenantId: String,
        firmId: String,
        version: Int,
        clientFileId: String?,
        ocrEventId: String,
        status: MetadataExtractionStatus,
        errors: String?,
        metadataJson: String,
        provenanceJson: String,
        textSha256: String?
    ): MetadataRow {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but write targets '$tenantId' — refusing to mix tenants"
        }
        val params = MapSqlParameterSource()
            .addValue("id", UUID.randomUUID())
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
            .addValue("version", version)
            .addValue("clientFileId", UuidBinds.bind(clientFileId))
            .addValue("ocrEventId", ocrEventId)
            .addValue("textSha", textSha256)
            .addValue("status", status.name)
            .addValue("errors", errors)
            .addValue("metadata", metadataJson, java.sql.Types.OTHER)
            .addValue("provenance", provenanceJson, java.sql.Types.OTHER)
            .addValue("now", java.sql.Timestamp.from(Instant.now()))
        val inserted = try {
            jdbc.update(
                "INSERT INTO tenant_common.document_metadata " +
                    "(id, tenant_id, firm_id, document_id, document_version, client_file_id, " +
                    " ocr_event_id, text_sha256, status, errors, metadata, provenance, extracted_at, updated_at) " +
                    "VALUES (:id, :tenantId, :firmId, :documentId, :version, :clientFileId, " +
                    " :ocrEventId, :textSha, :status, :errors, :metadata, :provenance, :now, :now)",
                params
            ) == 1
        } catch (_: org.springframework.dao.DuplicateKeyException) {
            false
        }
        return if (inserted) {
            byDocument(documentId, tenantId, firmId)!!
        } else {
            // Replayed / concurrent occurrence: refresh the existing row
            // (latest-wins). The refresh is guarded by the document key.
            refresh(
                documentId, tenantId, firmId, version, clientFileId, ocrEventId,
                status, errors, metadataJson, provenanceJson, textSha256
            )
        }
    }

    /** Latest-wins refresh of the existing row (the `UPDATE` half of upsert). */
    fun refresh(
        documentId: String,
        tenantId: String,
        firmId: String,
        version: Int,
        clientFileId: String?,
        ocrEventId: String,
        status: MetadataExtractionStatus,
        errors: String?,
        metadataJson: String,
        provenanceJson: String,
        textSha256: String?
    ): MetadataRow {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but write targets '$tenantId' — refusing to mix tenants"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("documentId", UuidBinds.bind(documentId))
            .addValue("version", version)
            .addValue("clientFileId", UuidBinds.bind(clientFileId))
            .addValue("ocrEventId", ocrEventId)
            .addValue("textSha", textSha256)
            .addValue("status", status.name)
            .addValue("errors", errors)
            .addValue("metadata", metadataJson, java.sql.Types.OTHER)
            .addValue("provenance", provenanceJson, java.sql.Types.OTHER)
            .addValue("now", java.sql.Timestamp.from(Instant.now()))
        val affected = jdbc.update(
            "UPDATE tenant_common.document_metadata SET " +
                "document_version = :version, client_file_id = :clientFileId, " +
                "ocr_event_id = :ocrEventId, text_sha256 = :textSha, " +
                "status = :status, errors = :errors, metadata = :metadata, " +
                "provenance = :provenance, extracted_at = :now, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND document_id = :documentId",
            params
        )
        return if (affected == 1) {
            byDocument(documentId, tenantId, firmId)!!
        } else {
            error("refresh matched no row for document $documentId — row vanished mid-upsert?")
        }
    }

    /**
     * Read the document's metadata row, scoped to (bound tenant, [firmId]).
     * `null` ⇒ no extraction record yet (or none for this firm — the scoped
     * lookup returns nothing → fail-closed, no cross-tenant/cross-firm read).
     */
    fun byDocument(documentId: String, tenantId: String, firmId: String): MetadataRow? {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but read targets '$tenantId' — refusing a cross-tenant read"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        return jdbc.query(
            "SELECT * FROM tenant_common.document_metadata " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId",
            params, rowMapper
        ).singleOrNull()
    }

    /**
     * Drain path: the oldest PENDING row for the acting tenant (optionally
     * within one firm) — parked non-text documents waiting on a real OCR
     * pass. Re-read through [byDocument] on each tick.
     */
    fun oldestPending(firmId: String?): String? {
        val tenant = requireTenant()
        val selectParams = MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenant))
        val firmClause = if (firmId != null) "AND firm_id = :firmId" else ""
        if (firmId != null) selectParams.addValue("firmId", UuidBinds.bind(firmId))
        return jdbc.queryForList(
            "SELECT document_id FROM tenant_common.document_metadata " +
                "WHERE tenant_id = :tenantId $firmClause AND status = 'PENDING' " +
                "ORDER BY updated_at ASC LIMIT 1",
            selectParams, String::class.java
        ).firstOrNull()
    }

    /**
     * Ownership + accessibility validation for the source document: read the
     * captured file row scoped to (bound tenant, [firmId]). Returns `null`
     * when the document does not exist OR belongs to a different firm/tenant
     * (the scoped lookup returns nothing → fail-closed, no cross-tenant read).
     * Carries `storageKey` + `mimeType` so the text provider can be consulted.
     */
    fun findDocument(documentId: String, firmId: String): OwnedDocument? {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        val row = try {
            jdbc.queryForMap(
                "SELECT storage_key, mime_type, original_name, tenant_id, firm_id, client_file_id FROM tenant_common.files " +
                    "WHERE id = :documentId AND tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL",
                params
            )
        } catch (_: org.springframework.dao.EmptyResultDataAccessException) {
            return null
        }
        return OwnedDocument(
            documentId = documentId,
            storageKey = row["storage_key"] as String,
            mimeType = row["mime_type"] as String?,
            /** The capture-time original name (V28 `files.original_name`) — queue content, §4. */
            originalName = row["original_name"] as String?,
            tenantId = row["tenant_id"].toString(),
            firmId = row["firm_id"].toString(),
            clientFileId = row["client_file_id"]?.toString()
        )
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "DocumentMetadataStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** The (tenant, firm)-scoped source document row an extraction reads from. */
    data class OwnedDocument(
        val documentId: String,
        val storageKey: String,
        val mimeType: String?,
        /** The capture-time original name (V28 `files.original_name`). */
        val originalName: String?,
        val tenantId: String,
        val firmId: String,
        /** Null means a firm-level General Inbox upload with no client destination yet. */
        val clientFileId: String?
    )

    /** A `tenant_common.document_metadata` row; JSON payloads stay raw. */
    data class MetadataRow(
        val documentId: String,
        val tenantId: String,
        val firmId: String,
        val documentVersion: Int,
        val ocrEventId: String?,
        val status: MetadataExtractionStatus,
        val errors: String?,
        val metadataJson: String,
        val provenanceJson: String,
        val textSha256: String?,
        val extractedAt: Instant?,
        val updatedAt: Instant?
    ) {
        /** Parsed structured result (stored JSONB). */
        fun metadata(objectMapper: com.fasterxml.jackson.databind.ObjectMapper): DocumentMetadata? =
            objectMapper.readValue(metadataJson, DocumentMetadata::class.java)

        /** Parsed OCR provenance block (stored JSONB); `{}` → all-null. */
        fun provenance(objectMapper: com.fasterxml.jackson.databind.ObjectMapper): ExtractionProvenance =
            objectMapper.readValue(provenanceJson, ExtractionProvenance::class.java)
    }
}
