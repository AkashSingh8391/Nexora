package com.nexora.capture.correction

import com.nexora.capture.store.UuidBinds
import com.nexora.shared.tenant.TenantContext
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * JDBC persistence for `tenant_common.document_corrections` — the append-only,
 * versioned staff-correction log (§2.B "store corrections separately and
 * versioned"; §14 "maintain a full audit history of corrections").
 *
 *  - [append] adds a NEW version of a field (never rewrites an earlier one);
 *    the UNIQUE (tenant, document, field, version) index is the race backstop
 *    — a concurrent correction of the same field takes the next version.
 *  - [latest] / [latestByField] read the newest version (filing resolves the
 *    financial year here: a correction always wins over the extracted value).
 *
 * The extractor's result (`document_metadata`) is NEVER written by this
 * store — corrections live in their own table; the original stays the source
 * of record (§2 "do not overwrite the original OCR extraction").
 *
 * Portability: plain SQL, same conventions as the sibling stores — every
 * read/write scoped by the acting [TenantContext] + `tenant_id`/`firm_id`;
 * RLS (V6) is the independent second layer on PostgreSQL.
 */
class CorrectionStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<CorrectionRow> =
        RowMapper { rs, _ ->
            CorrectionRow(
                documentId = rs.getString("document_id"),
                field = rs.getString("field"),
                originalValue = rs.getString("original_value"),
                correctedValue = rs.getString("corrected_value"),
                correctedBy = rs.getString("corrected_by"),
                reason = rs.getString("reason"),
                version = rs.getInt("version"),
                correctedAt = rs.getTimestamp("corrected_at")?.toInstant()
            )
        }

    /**
     * Append version [version] of a field correction. `version` must equal
     * the current max version + 1 (the caller computes it via [latest]); a
     * collision means a concurrent writer grabbed that version first —
     * the caller re-reads and retries with the next version (§7 idempotency:
     * a re-sent correction request is a NEW version only when its value
     * differs, the service decides).
     *
     * @return the row just written.
     */
    fun append(
        documentId: String,
        tenantId: String,
        firmId: String,
        field: String,
        originalValue: String?,
        correctedValue: String,
        correctedBy: String,
        reason: String?,
        version: Int
    ): CorrectionRow {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but write targets '$tenantId' — refusing to mix tenants"
        }
        require(version >= 1) { "correction version must be >= 1, got $version" }
        val id = UUID.randomUUID()
        val affected = jdbc.update(
            "INSERT INTO tenant_common.document_corrections " +
                "(id, tenant_id, firm_id, document_id, field, original_value, corrected_value, " +
                " corrected_by, reason, version, corrected_at) " +
                "VALUES (:id, :tenantId, :firmId, :documentId, :field, :original, :corrected, " +
                " :correctedBy, :reason, :version, :now)",
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("tenantId", UuidBinds.bind(tenantId))
                .addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId))
                .addValue("field", field)
                .addValue("original", originalValue)
                .addValue("corrected", correctedValue)
                .addValue("correctedBy", UuidBinds.bind(correctedBy))
                .addValue("reason", reason)
                .addValue("version", version)
                .addValue("now", java.sql.Timestamp.from(java.time.Instant.now()))
        )
        check(affected == 1) { "correction append affected $affected row(s) — version collision or tenant mix" }
        return byVersion(documentId, field, version, tenantId, firmId)!!
    }

    /** The newest version of a field for this document (null when none). */
    fun latest(documentId: String, field: String, tenantId: String, firmId: String): CorrectionRow? {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for correction read" }
        return jdbc.query(
            "SELECT document_id, field, original_value, corrected_value, corrected_by, " +
                "reason, version, corrected_at " +
                "FROM tenant_common.document_corrections " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "AND field = :field ORDER BY version DESC LIMIT 1",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId)).addValue("field", field),
            rowMapper
        ).singleOrNull()
    }

    /** The full versioned history of one field, newest first (§2.D). */
    fun history(documentId: String, field: String, tenantId: String, firmId: String): List<CorrectionRow> {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for correction history read" }
        return jdbc.query(
            "SELECT document_id, field, original_value, corrected_value, corrected_by, " +
                "reason, version, corrected_at " +
                "FROM tenant_common.document_corrections " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "AND field = :field ORDER BY version DESC",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId)).addValue("field", field),
            rowMapper
        )
    }

    /** The document's correction history across ALL fields, newest first. */
    fun allForDocument(documentId: String, tenantId: String, firmId: String): List<CorrectionRow> {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for correction history read" }
        return jdbc.query(
            "SELECT document_id, field, original_value, corrected_value, corrected_by, " +
                "reason, version, corrected_at " +
                "FROM tenant_common.document_corrections " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "ORDER BY corrected_at DESC, version DESC",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId)),
            rowMapper
        )
    }

    private fun byVersion(
        documentId: String, field: String, version: Int, tenantId: String, firmId: String
    ): CorrectionRow? {
        return jdbc.query(
            "SELECT document_id, field, original_value, corrected_value, corrected_by, " +
                "reason, version, corrected_at " +
                "FROM tenant_common.document_corrections " +
            "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "AND field = :field AND version = :version",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId)).addValue("field", field)
                .addValue("version", version),
            rowMapper
        ).singleOrNull()
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "CorrectionStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** A `tenant_common.document_corrections` row (one version of one field). */
    data class CorrectionRow(
        val documentId: String,
        val field: String,
        /** The extractor's value at correction time (null = field was absent). */
        val originalValue: String?,
        val correctedValue: String,
        val correctedBy: String,
        val reason: String?,
        val version: Int,
        val correctedAt: java.time.Instant?
    )
}
