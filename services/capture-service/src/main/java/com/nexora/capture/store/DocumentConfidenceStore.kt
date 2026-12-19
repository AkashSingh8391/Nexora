package com.nexora.capture.store

import com.nexora.shared.tenant.TenantContext
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * JDBC persistence for `tenant_common.document_confidence` rows — one row
 * per (tenant, document), latest-wins on re-evaluation (a re-published
 * classified event refreshes the SAME row, §7 "Ensure idempotent
 * processing").
 *
 * Portability: plain SQL only (no `ON CONFLICT`, no `RETURNING`) — the
 * idempotent upsert is a plain INSERT under UNIQUE(tenant_id, document_id);
 * a replayed event violates it (SQLState 23505 on BOTH PostgreSQL and H2)
 * and the row is refreshed in place instead.
 *
 * Every read/write is scoped by the acting [TenantContext] AND the
 * `tenant_id`/`firm_id` columns; on PostgreSQL RLS (ENABLE + FORCE, V4
 * policy) is the independent second layer → fail-closed.
 */
class DocumentConfidenceStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<ConfidenceRow> =
        RowMapper { rs, _ ->
            ConfidenceRow(
                documentId = rs.getString("document_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                ocrEventId = rs.getString("ocr_event_id"),
                decision = rs.getString("decision"),
                classificationConfidence = rs.getBigDecimal("classification_confidence")?.toDouble(),
                matchingConfidence = rs.getBigDecimal("matching_confidence")?.toDouble(),
                resultJson = rs.getString("result"),
                processedAt = rs.getTimestamp("processed_at")?.toInstant(),
                updatedAt = rs.getTimestamp("updated_at")?.toInstant()
            )
        }

    /**
     * Idempotent per document: first occurrence inserts, a replayed /
     * re-evaluated event refreshes the row in place (latest-wins).
     */
    fun upsert(
        documentId: String,
        tenantId: String,
        firmId: String,
        ocrEventId: String?,
        decision: String,
        classificationConfidence: Double?,
        matchingConfidence: Double?,
        resultJson: String
    ): ConfidenceRow {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but write targets '$tenantId' — refusing to mix tenants"
        }
        val now = java.sql.Timestamp.from(Instant.now())
        val params = MapSqlParameterSource()
            .addValue("id", UUID.randomUUID())
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
            .addValue("ocrEventId", ocrEventId)
            .addValue("decision", decision)
            .addValue("classConfidence", classificationConfidence)
            .addValue("matchConfidence", matchingConfidence)
            .addValue("result", resultJson, java.sql.Types.OTHER)
            .addValue("now", now)
        val inserted = try {
            jdbc.update(
                "INSERT INTO tenant_common.document_confidence " +
                    "(id, tenant_id, firm_id, document_id, ocr_event_id, decision, " +
                    " classification_confidence, matching_confidence, result, processed_at, updated_at) " +
                    "VALUES (:id, :tenantId, :firmId, :documentId, :ocrEventId, :decision, " +
                    " :classConfidence, :matchConfidence, :result, :now, :now)",
                params
            ) == 1
        } catch (_: DuplicateKeyException) {
            false
        }
        return if (inserted) {
            byDocument(documentId, tenantId, firmId)!!
        } else {
            jdbc.update(
                "UPDATE tenant_common.document_confidence SET " +
                    "ocr_event_id = :ocrEventId, decision = :decision, " +
                    "classification_confidence = :classConfidence, matching_confidence = :matchConfidence, " +
                    "result = :result, processed_at = :now, updated_at = :now " +
                    "WHERE tenant_id = :tenantId AND document_id = :documentId",
                params
            )
            byDocument(documentId, tenantId, firmId)!!
        }
    }

    /** Read the document's confidence row, scoped to (tenant, firm). */
    fun byDocument(documentId: String, tenantId: String, firmId: String): ConfidenceRow? {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but read targets '$tenantId' — refusing a cross-tenant read"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        return jdbc.query(
            "SELECT * FROM tenant_common.document_confidence " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId",
            params, rowMapper
        ).singleOrNull()
    }

    /** Count of rows for a document — idempotency assertions. */
    fun rowCount(documentId: String): Int {
        requireTenant()
        val row = jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_confidence WHERE document_id = :documentId",
            MapSqlParameterSource().addValue("documentId", UuidBinds.bind(documentId))
        )
        return (row["n"] as Number).toInt()
    }

    /**
     * V10 auto-file drain claim: every AUTO-processed document that has no
     * FILIED filing record yet (a PENDING intent or a young FAILED/EXCEPTION
     * IS claimable — that is the retry lane), in EVERY tenant, oldest first.
     *
     * The drain runner owns no [TenantContext] (scheduler thread), so under
     * RLS-FORCE a plain tenant-scoped scan would fail closed to zero rows —
     * the cross-tenant claim is the D-017 posture (V7/V8), mirrored here for
     * the high-confidence lane:
     *  - PostgreSQL: the SECURITY DEFINER `tenant_common.claim_unfiled_auto_processed_docs`
     *    function (V10), owned by nexora_migrator (BYPASSRLS). The claim is
     *    READ-ONLY on `document_confidence` (this store remains the writer,
     *    and [upsert] is idempotent) — a racing or repeated claim is
     *    harmless; the filing attempt itself runs under the CLAIMED row's
     *    tenant context.
     *  - H2 (test profile — no PL/pgSQL): the identical rule in portable SQL
     *    (no tenant binding required — H2 has no RLS layer).
     *
     * Bounds: [maxAttempts] stops a document whose filing record already
     * exhausted [maxAttempts] FAILED/EXCEPTION attempts being re-driven
     * (it is left for a human, with the last error on the filing record);
     * a LIVE `files` row is required (soft-deleted documents are not
     * placed).
     *
     * The caller MUST NOT hold a tenant context; it binds one per claimed
     * row before touching tenant-scoped stores.
     */
    fun claimUnfiledAutoProcessed(maxRows: Int, maxAttempts: Int): List<UnfiledAutoProcessed> {
        check(TenantContext.tenantId() == null) {
            "claimUnfiledAutoProcessed is a tenant-LESS drain claim — refusing a bound context"
        }
        if (!nativeClaimAvailable) return claimUnfiledAutoProcessedPortable(maxRows, maxAttempts)

        val params = MapSqlParameterSource()
            .addValue("maxRows", maxRows)
            // BOTH args are INTEGER in the V10 signature — a Long bind is
            // sent as INT8 and the function does not resolve (the V7 live
            // regression, same binding rule).
            .addValue("maxAttempts", maxAttempts)
        // V10 names the output columns `d_*` (no plpgsql shadowing); alias
        // them back to plain names.
        return jdbc.query(
            "SELECT d_tenant_id AS tenant_id, d_firm_id AS firm_id, " +
                "d_document_id AS document_id, d_decision AS decision " +
                "FROM tenant_common.claim_unfiled_auto_processed_docs(:maxRows, :maxAttempts)",
            params,
            { rs, _ ->
                UnfiledAutoProcessed(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    decision = rs.getString("decision")
                )
            }
        )
    }

    /** H2-only portable edition of [claimUnfiledAutoProcessed]. */
    private fun claimUnfiledAutoProcessedPortable(maxRows: Int, maxAttempts: Int): List<UnfiledAutoProcessed> =
        jdbc.query(
            "SELECT c.tenant_id AS tenant_id, c.firm_id AS firm_id, " +
                "c.document_id AS document_id, c.decision AS decision " +
                "FROM tenant_common.document_confidence c " +
                "WHERE c.decision = 'AUTO_PROCESS' " +
                "  AND NOT EXISTS (SELECT 1 FROM tenant_common.document_filing f " +
                "                  WHERE f.tenant_id = c.tenant_id AND f.document_id = c.document_id " +
                "                    AND f.status = 'FILIED') " +
                "  AND NOT EXISTS (SELECT 1 FROM tenant_common.document_filing f " +
                "                  WHERE f.tenant_id = c.tenant_id AND f.document_id = c.document_id " +
                "                    AND f.status IN ('FAILED','EXCEPTION') AND f.attempts >= :maxAttempts) " +
                "  AND EXISTS (SELECT 1 FROM tenant_common.files f " +
                "              WHERE f.id = c.document_id AND f.tenant_id = c.tenant_id " +
                "                AND f.firm_id = c.firm_id AND f.deleted_at IS NULL) " +
                "ORDER BY c.updated_at, c.id " +
                "LIMIT :maxRows",
            MapSqlParameterSource().addValue("maxRows", maxRows).addValue("maxAttempts", maxAttempts),
            { rs, _ ->
                UnfiledAutoProcessed(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    decision = rs.getString("decision")
                )
            }
        )

    /** A V10 drain-claim row (no tenant binding — the caller binds it). */
    data class UnfiledAutoProcessed(
        val tenantId: String,
        val firmId: String,
        val documentId: String,
        val decision: String?
    )

    /**
     * One-shot capability probe: is the V10 `claim_unfiled_auto_processed_docs`
     * SECURITY DEFINER function present? On a migrated PostgreSQL schema
     * yes; on the H2 test profile (no PL/pgSQL) no — so the native branch
     * (Postgres) vs the portable fallback (H2) is chosen without JDBC
     * metadata spelunking. Evaluated lazily, cached, swallowed: a transient
     * probe failure just means "use the portable branch" (correct on H2,
     * safe on Postgres — the portable SQL is the identical rule).
     */
    private val nativeClaimAvailable: Boolean by lazy {
        try {
            val row = jdbc.queryForMap(
                "SELECT COUNT(*) AS c FROM information_schema.routines " +
                    "WHERE routine_schema = 'tenant_common' " +
                    "AND routine_name = 'claim_unfiled_auto_processed_docs'",
                MapSqlParameterSource()
            )
            row["c"] != null && (row["c"] as Number).toLong() > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "DocumentConfidenceStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** A `tenant_common.document_confidence` row; the result JSON stays raw. */
    data class ConfidenceRow(
        val documentId: String,
        val tenantId: String,
        val firmId: String,
        val ocrEventId: String?,
        val decision: String?,
        val classificationConfidence: Double?,
        val matchingConfidence: Double?,
        val resultJson: String,
        val processedAt: Instant?,
        val updatedAt: Instant?
    )
}
