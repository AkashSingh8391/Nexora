package com.haawks.capture.search

import com.haawks.capture.store.UuidBinds
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant

/**
 * Sprint 6 (F3 "Search & filters / document discovery"): the staff-facing
 * document search + capture-log feed, over the EXISTING `tenant_common`
 * tables the capture pipeline already writes to — `files` (the Smart Drive
 * documents, V1/V28), `document_captures` (the capture registry, V31),
 * `document_classification` (V3) and `clients` / `client_files` (core-app
 * V1). No new table, no new schema — this is a READ-ONLY projection the
 * same way [com.haawks.capture.filing.FilingContextStore] is (DB-level
 * reuse, never a second system, §14).
 *
 * Isolation: every query is scoped by the acting [TenantContext] AND the
 * `tenant_id` / `firm_id` columns; on PostgreSQL the RLS policies on
 * `tenant_common` are the independent second layer (fail-closed, §7).
 * Portability: plain portable SQL only (no `ILIKE` — H2's PostgreSQL mode
 * supports it, but `LOWER() LIKE LOWER()` keeps the behaviour identical on
 * both backends and avoids a dialect fork), exactly as the filing store.
 */
class DocumentSearchStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    /**
     * One row of a search result: a live Smart-Drive document the caller may
     * see, projected with the context a reviewer needs to act on it (client,
     * type / category, provenance source, upload time).
     */
    data class Hit(
        val documentId: String,
        val clientFileId: String,
        val clientId: String?,
        val clientName: String?,
        val originalName: String?,
        val documentType: String?,
        val category: String?,
        /** The capture-channel that produced the document (`upload_source`). */
        val source: String?,
        val uploadedAt: Instant?,
        val sizeBytes: Long?,
    )

    data class SearchQuery(
        /** Full-text fragment, matched case-insensitively against the document name. */
        val q: String? = null,
        val clientId: String? = null,
        val documentType: String? = null,
        val category: String? = null,
        val source: String? = null,
        val from: Instant? = null,
        val to: Instant? = null,
        val limit: Int = 50,
    )

    data class CaptureEntry(
        val documentId: String,
        val originalName: String,
        val source: String,
        val uploadedBy: String?,
        val capturedAt: Instant?,
        val status: String,
    )

    /**
     * The object-tier read predicate over a client-file expression
     * ([cfExpr] = the column to test, e.g. `f.client_file_id`): the caller
     * holds a live read-tier access when either
     *  - a direct grant in `client_file_grants` (not revoked, unexpired,
     *    permission `read` OR `write` — a write grant implies read, the
     *    same rule core-app `ClientFileGrantService.hasAccess` applies), or
     *  - a work-group membership on that client file with `read`/`write`.
     *
     * Written as an inline `EXISTS` predicate so the filter runs IN the
     * result query itself (no client-file-id array bind — portable across
     * H2's PostgreSQL mode and native PostgreSQL, no `IN :array` array
     * type). A caller with no grants matches nothing: the object tier
     * FILTERS (§7.3 "results permission-filtered"), it never denies the
     * request.
     */


    /**
     * The staff document search: live documents the caller can read,
     * projected with client / type / category / source context.
     * [userId] + [bypass] carry the object tier: `bypass` (a `*`-role
     * caller) sees the whole firm; otherwise the result is filtered to
     * client files the caller holds a live read grant on
     * ([objectTierClause]). All filters are optional AND-ed. `q` matches
     * the document name (the Smart-Drive filename / original name)
     * case-insensitively — the MVP's full-text layer is name-based; the
     * captured document text is not indexed here (no OpenSearch in the
     * MVP, the search is a server-side Postgres projection, §6.7).
     */
    fun search(
        tenantId: String,
        firmId: String,
        userId: String,
        bypass: Boolean,
        query: SearchQuery
    ): List<Hit> {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for document search" }

        val where = mutableListOf("f.tenant_id = :tid", "f.firm_id = :fid", "f.deleted_at IS NULL")
        val p = MapSqlParameterSource()
            .addValue("tid", UuidBinds.bind(tenantId))
            .addValue("fid", UuidBinds.bind(firmId))

        if (!bypass) {
            where += objectTierClause("f.client_file_id", userId, tenantId, firmId, p)
        }
        val frag = query.q?.trim()?.takeIf { it.isNotEmpty() }
        if (frag != null) {
            where += "(LOWER(f.original_name) LIKE LOWER(:q) OR LOWER(f.filename) LIKE LOWER(:q))"
            p.addValue("q", "%$frag%")
        }
        if (query.clientId != null) {
            where += "cf.client_id = :clientId"
            p.addValue("clientId", UuidBinds.bind(query.clientId))
        }
        if (query.documentType != null) {
            where += "dcl.document_type = :docType"
            p.addValue("docType", query.documentType)
        }
        if (query.category != null) {
            where += "dcl.category = :category"
            p.addValue("category", query.category)
        }
        if (query.source != null) {
            // The source lives on the capture registry (upload_source), one
            // row per (document, version). Match ANY capture of this doc.
            where += "EXISTS (SELECT 1 FROM tenant_common.document_captures dc " +
                "WHERE dc.document_id = f.id AND dc.tenant_id = f.tenant_id " +
                "AND dc.firm_id = f.firm_id AND dc.upload_source = :source)"
            p.addValue("source", query.source)
        }
        if (query.from != null) {
            where += "f.uploaded_at >= :fromAt"
            p.addValue("fromAt", java.sql.Timestamp.from(query.from))
        }
        if (query.to != null) {
            where += "f.uploaded_at <= :toAt"
            p.addValue("toAt", java.sql.Timestamp.from(query.to))
        }

        // The `source` per document is a scalar correlated subquery (the most
        // recent capture's upload_source) rather than a LATERAL join: a scalar
        // subquery is portable across H2 (PostgreSQL mode) and PostgreSQL,
        // while LATERAL is not guaranteed on the test mirror. The ORDER BY
        // uses COALESCE(captured_at, registered_at) so a NULL captured_at
        // (a PENDING capture) never sorts to the top — the same idiom
        // captureLog uses.
        val sql =
            "SELECT f.id AS docId, f.client_file_id AS cfId, cf.client_id AS clientId, " +
                "c.name AS clientName, f.original_name AS originalName, f.filename AS filename, " +
                "dcl.document_type AS docType, dcl.category AS category, " +
                "(SELECT dc.upload_source FROM tenant_common.document_captures dc " +
                "  WHERE dc.document_id = f.id AND dc.tenant_id = f.tenant_id AND dc.firm_id = f.firm_id " +
                "  ORDER BY COALESCE(dc.captured_at, dc.registered_at) DESC, dc.registered_at DESC " +
                "  LIMIT 1) AS source, " +
                "f.uploaded_at AS uploadedAt, f.size_bytes AS sizeBytes " +
                "FROM tenant_common.files f " +
                "JOIN tenant_common.client_files cf ON cf.id = f.client_file_id " +
                "  AND cf.tenant_id = f.tenant_id AND cf.firm_id = f.firm_id AND cf.deleted_at IS NULL " +
                "LEFT JOIN tenant_common.clients c ON c.id = cf.client_id " +
                "  AND c.tenant_id = f.tenant_id AND c.firm_id = f.firm_id AND c.deleted_at IS NULL " +
                "LEFT JOIN tenant_common.document_classification dcl ON dcl.document_id = f.id " +
                "  AND dcl.tenant_id = f.tenant_id AND dcl.firm_id = f.firm_id " +
                "WHERE " + where.joinToString(" AND ") + " " +
                "ORDER BY f.uploaded_at DESC, f.id DESC " +
                "LIMIT :lim"
        p.addValue("lim", query.limit.coerceIn(1, 500))

        return jdbc.query(sql, p) { rs, _ ->
            Hit(
                documentId = rs.getString("docId"),
                clientFileId = rs.getString("cfId"),
                clientId = rs.getString("clientId"),
                clientName = rs.getString("clientName"),
                originalName = (rs.getString("originalName") ?: rs.getString("filename")),
                documentType = rs.getString("docType"),
                category = rs.getString("category"),
                source = rs.getString("source"),
                uploadedAt = rs.getTimestamp("uploadedAt")?.toInstant(),
                sizeBytes = rs.getLong("sizeBytes").takeUnless { rs.wasNull() },
            )
        }
    }

    /**
     * The F3 "capture log highlights" feed: the firm's most recent capture
     * registry rows (the provenance of what flowed into Smart Drive) with
     * the original path / channel / uploader, newest first. Permission-
     * filtered like [search]: [bypass] (a `*`-role caller) sees the whole
     * firm, otherwise the feed is limited to captures whose client file the
     * caller holds a live read grant on ([objectTierClause]).
     */
    fun captureLog(
        tenantId: String,
        firmId: String,
        userId: String,
        bypass: Boolean,
        limit: Int = 20,
    ): List<CaptureEntry> {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for capture-log read" }
        val p = MapSqlParameterSource()
            .addValue("tid", UuidBinds.bind(tenantId))
            .addValue("fid", UuidBinds.bind(firmId))
            .addValue("lim", limit.coerceIn(1, 500))
        // The outer table is ALIASED: the object-tier clause correlates its
        // EXISTS subqueries on `dcap.client_file_id` — an unqualified column
        // would be shadowed by the inner grant/membership table's own
        // `client_file_id` (a self-comparison, EXISTS always true — the
        // same correlation hazard that qualifies `f.client_file_id` in
        // [search]).
        val visClause = if (!bypass) {
            " AND " + objectTierClause("dcap.client_file_id", userId, tenantId, firmId, p)
        } else ""
        return jdbc.query(
            "SELECT dcap.document_id AS document_id, dcap.original_name AS original_name, " +
                "dcap.upload_source AS upload_source, dcap.uploaded_by AS uploaded_by, " +
                "dcap.captured_at AS captured_at, dcap.status AS status " +
                "FROM tenant_common.document_captures dcap " +
                "WHERE dcap.tenant_id = :tid AND dcap.firm_id = :fid$visClause " +
                "ORDER BY COALESCE(captured_at, registered_at) DESC " +
                "LIMIT :lim",
            p,
            { rs, _ ->
                CaptureEntry(
                    documentId = rs.getString("document_id"),
                    originalName = rs.getString("original_name"),
                    source = rs.getString("upload_source"),
                    uploadedBy = rs.getString("uploaded_by"),
                    capturedAt = rs.getTimestamp("captured_at")?.toInstant(),
                    status = rs.getString("status"),
                )
            }
        )
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "DocumentSearchStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }
}

    internal fun objectTierClause(
        cfExpr: String,
        userId: String,
        tenantId: String,
        firmId: String,
        p: MapSqlParameterSource, write: Boolean = false
    ): String {
        p.addValue("tid", UuidBinds.bind(tenantId)).addValue("fid", UuidBinds.bind(firmId))
        p.addValue("uid", UuidBinds.bind(userId))
        p.addValue("now", java.sql.Timestamp.from(Instant.now()))
        val permissions = if (write) "('write')" else "('read','write')"
    return "(EXISTS (SELECT 1 FROM tenant_common.client_file_grants g " +
            "WHERE g.client_file_id = $cfExpr AND g.user_id = :uid AND g.tenant_id = :tid AND g.firm_id = :fid " +
            "AND g.revoked_at IS NULL AND (g.expires_at IS NULL OR g.expires_at > :now) " +
            "AND g.permission IN $permissions) " +
            "OR EXISTS (SELECT 1 FROM tenant_common.work_group_members wg " +
            "WHERE wg.client_file_id = $cfExpr AND wg.user_id = :uid AND wg.tenant_id = :tid AND wg.firm_id = :fid " +
            "AND wg.client_file_id IS NOT NULL AND wg.permission IN $permissions))"
    }
