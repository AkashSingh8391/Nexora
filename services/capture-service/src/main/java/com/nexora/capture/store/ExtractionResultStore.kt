package com.nexora.capture.store

import com.nexora.shared.tenant.TenantContext
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * JDBC persistence for OCR extraction results
 * (`tenant_common.extraction_results`, V4 — renumbered from V2 after the Sprint_4 merge added the metadata/classification V2/V3).
 *
 * Mirrors [ProcessingJobStore]'s posture: every statement is scoped by the
 * bound tenant AND the explicit `tenant_id`/`firm_id` columns (PostgreSQL
 * RLS is the independent second layer; on H2 the WHERE clauses are what
 * gets exercised). JSON is stored as a plain string column — PostgreSQL
 * sees JSONB (Flyway's DDL), H2 sees CLOB — the store's SQL is portable
 * because it only ever binds/reads TEXT.
 *
 * Idempotency (§5 "prevent duplicate processing"): [existsForEvent] is
 * the check the worker does BEFORE spawning OCR; the UNIQUE
 * (tenant, event) index is the backstop that makes a race between two
 * workers impossible (the loser's insert is a duplicate no-op).
 */
class ExtractionResultStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /** A stored extraction result row. */
    data class ExtractionRow(
        val id: String,
        val eventId: String,
        val tenantId: String,
        val firmId: String,
        val documentId: String,
        val status: String,
        val fileType: String?,
        val totalPages: Int?,
        val failedPages: Int,
        val fallbackPages: Int,
        val avgConfidence: Double?,
        /** JSON array of page results (as stored). */
        val pagesJson: String?,
        /** The combined, page-ordered extracted text. */
        val combinedText: String?,
        val methodCountsJson: String?,
        val elapsedMs: Long?,
        val lastError: String?
    )

    private val rowMapper: RowMapper<ExtractionRow> =
        RowMapper { rs, _ ->
            ExtractionRow(
                id = rs.getString("id"),
                eventId = rs.getString("event_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                documentId = rs.getString("document_id"),
                status = rs.getString("status"),
                fileType = rs.getString("file_type"),
                totalPages = rs.getObject("total_pages") as? Int,
                failedPages = rs.getInt("failed_pages"),
                fallbackPages = rs.getInt("fallback_pages"),
                avgConfidence = rs.getObject("avg_confidence") as? Double,
                pagesJson = rs.getString("pages"),
                combinedText = rs.getString("combined"),
                methodCountsJson = rs.getString("method_counts"),
                elapsedMs = rs.getObject("elapsed_ms") as? Long,
                lastError = rs.getString("last_error")
            )
        }

    /** True when this (tenant, event) already has a stored result. */
    fun existsForEvent(eventId: String): Boolean {
        val tenant = requireTenant()
        return jdbc.query(
            "SELECT 1 FROM tenant_common.extraction_results " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenant)).addValue("eventId", eventId),
            { rs, _ -> rs.getInt(1) }
        ).singleOrNull() != null
    }

    /**
     * Store the structured OCR result for a job occurrence. Idempotent:
     * a second store for the same (tenant, event) is a no-op (the UNIQUE
     * index reports the duplicate, mirroring [ProcessingJobStore]'s
     * exactly-once job model).
     *
     * @return the persisted row's `id` (the extraction result id), or `null`
     *  when this (tenant, event) already had a stored result and the insert
     *  was the duplicate no-op. The non-null id is the `extractionResultId`
     *  the P0-2 publisher carries on the `OCR_COMPLETED` event; a `null`
     *  return signals "already stored, do not re-announce".
     */
    fun store(eventId: String, r: OcrExtractionRecord): String? {
        val tenant = requireTenant()
        // D-011: bind the generated primary key as a java.util.UUID object —
        // PostgreSQL never casts varchar→uuid implicitly (H2's test mirror
        // coerces it, which is why the string form survived in tests).
        val id: UUID = UUID.randomUUID()
        val params = MapSqlParameterSource()
            .addValue("id", id)
            .addValue("eventId", eventId)
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("firmId", UuidBinds.bind(TenantContext.firmId()))
            .addValue("documentId", UuidBinds.bind(r.documentId))
            .addValue("status", r.status)
            .addValue("fileType", r.fileType)
            .addValue("totalPages", r.totalPages)
            .addValue("failedPages", r.failedPages)
            .addValue("fallbackPages", r.fallbackPages)
            .addValue("avgConfidence", r.avgConfidence)
            .addValue("pages", r.pagesJson, if (r.pagesJson == null) java.sql.Types.NULL else java.sql.Types.OTHER)
            .addValue("combined", r.combinedText)
            .addValue("methodCounts", r.methodCountsJson, if (r.methodCountsJson == null) java.sql.Types.NULL else java.sql.Types.OTHER)
            .addValue("elapsedMs", r.elapsedMs)
            .addValue("lastError", r.lastError)
        val affected = try {
            jdbc.update(
                "INSERT INTO tenant_common.extraction_results " +
                    "(id, event_id, tenant_id, firm_id, document_id, status, file_type, total_pages, " +
                    " failed_pages, fallback_pages, avg_confidence, pages, combined, method_counts, " +
                    " elapsed_ms, last_error) " +
                    "VALUES (:id, :eventId, :tenantId, :firmId, :documentId, :status, :fileType, " +
                    ":totalPages, :failedPages, :fallbackPages, :avgConfidence, :pages, :combined, " +
                    ":methodCounts, :elapsedMs, :lastError)",
                params
            )
        } catch (_: org.springframework.dao.DuplicateKeyException) {
            return null
        }
        check(affected == 1) { "unexpected insert affected=$affected for event $eventId" }
        return id.toString()
    }

    /** The stored result for an event (verification / integration reads). */
    fun byEvent(eventId: String): ExtractionRow? {
        val tenant = requireTenant()
        val params = MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenant)).addValue("eventId", eventId)
        return jdbc.query(
            "SELECT * FROM tenant_common.extraction_results " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            params, rowMapper
        ).singleOrNull()
    }

    /** Latest extraction for a document (the accessibility consumer). */
    fun latestForDocument(documentId: String): ExtractionRow? {
        val tenant = requireTenant()
        val params = MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenant)).addValue("docId", UuidBinds.bind(documentId))
        return jdbc.query(
            "SELECT * FROM tenant_common.extraction_results " +
                "WHERE tenant_id = :tenantId AND document_id = :docId " +
                "ORDER BY extracted_at DESC LIMIT 1",
            params, rowMapper
        ).singleOrNull()
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "ExtractionResultStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /**
     * The OCR payload the worker hands to [store] — mirrors the Python
     * service's `to_json_dict` shape. The JSON fields are pre-serialised
     * strings (the worker owns the serialisation; the store stays plain SQL).
     */
    data class OcrExtractionRecord(
        val documentId: String,
        val status: String,
        val fileType: String?,
        val totalPages: Int?,
        val failedPages: Int,
        val fallbackPages: Int,
        val avgConfidence: Double?,
        val pagesJson: String?,
        val combinedText: String?,
        val methodCountsJson: String?,
        val elapsedMs: Long?,
        val lastError: String?
    )
}
