package com.nexora.capture.store

import com.nexora.capture.review.ReviewStatus
import com.nexora.shared.tenant.TenantContext
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * JDBC persistence for `tenant_common.document_review_queue` rows — one
 * review item per (tenant, document). Two writers:
 *
 *  - The CONFIDENCE stage (pipeline) calls [upsertIfOpen]: it enqueues a new
 *    item, or refreshes the snapshot of an OPEN one (re-OCR / re-classified
 *    evidence changes while nobody has decided yet). A DECIDED item is a
 *    human outcome — the pipeline never re-opens it (§5), so [upsertIfOpen]
 *    returns `null` and leaves it untouched.
 *  - REVIEW operations (§5) call [recordDecision] / [claim]: guarded
 *    transitions (PENDING→IN_REVIEW→APPROVED/CORRECTED/REJECTED). An
 *    UPDATE that affects 0 rows means the state changed concurrently (or is
 *    not open) — both fail closed with [InvalidReviewStateException].
 *
 * Portability: plain SQL only, exactly as the other stores in this module.
 * Every read/write is scoped by the acting [TenantContext] AND the
 * `tenant_id`/`firm_id` columns; RLS (ENABLE + FORCE, V4 policy) is the
 * independent second layer on PostgreSQL.
 */
class DocumentReviewQueueStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<QueueRow> =
        RowMapper { rs, _ ->
            QueueRow(
                id = rs.getString("id"),
                documentId = rs.getString("document_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                originalFilename = rs.getString("original_filename"),
                documentType = rs.getString("document_type"),
                category = rs.getString("category"),
                metadataJson = rs.getString("metadata"),
                classificationConfidence = rs.getBigDecimal("classification_confidence")?.toDouble(),
                clientMatchingConfidence = rs.getBigDecimal("client_matching_confidence")?.toDouble(),
                suggestedClientId = rs.getString("suggested_client_id"),
                reviewReason = rs.getString("review_reason"),
                status = ReviewStatus.valueOf(rs.getString("status")),
                assignedClientId = rs.getString("assigned_client_id"),
                assignedDocumentType = rs.getString("assigned_document_type"),
                assignedCategory = rs.getString("assigned_category"),
                reviewerUserId = rs.getString("reviewer_user_id"),
                reviewNotes = rs.getString("review_notes"),
                enqueuedAt = rs.getTimestamp("enqueued_at")?.toInstant(),
                reviewedAt = rs.getTimestamp("reviewed_at")?.toInstant(),
                updatedAt = rs.getTimestamp("updated_at")?.toInstant()
            )
        }

    /**
     * Pipeline enqueue path (§7 idempotent): INSERT a new item; on
     * UNIQUE(tenant_id, document_id) collision refresh the row IN PLACE if
     * it is still open, and leave a decided item untouched (returns null).
     * Returns the current row (newly inserted, refreshed, or the decided
     * one that was skipped).
     */
    fun upsertIfOpen(
        documentId: String,
        tenantId: String,
        firmId: String,
        originalFilename: String?,
        documentType: String?,
        category: String?,
        metadataJson: String,
        classificationConfidence: Double?,
        clientMatchingConfidence: Double?,
        suggestedClientId: String?,
        reviewReason: String?
    ): QueueRow? {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but write targets '$tenantId' — refusing to mix tenants"
        }
        val params = baseParams(documentId, tenantId, firmId, originalFilename, documentType, category,
            metadataJson, classificationConfidence, clientMatchingConfidence, suggestedClientId, reviewReason)
        val inserted = try {
            jdbc.update(
                "INSERT INTO tenant_common.document_review_queue " +
                    "(id, tenant_id, firm_id, document_id, original_filename, document_type, category, " +
                    " metadata, classification_confidence, client_matching_confidence, suggested_client_id, " +
                    " review_reason, status, enqueued_at, updated_at) " +
                    "VALUES (:id, :tenantId, :firmId, :documentId, :filename, :docType, :category, " +
                    " :metadata, :classConfidence, :matchConfidence, :suggestedClient, :reviewReason, " +
                    " 'PENDING', :now, :now)",
                params
            ) == 1
        } catch (_: DuplicateKeyException) {
            false
        }
        if (inserted) return byDocument(documentId, tenantId, firmId)!!

        // Existing row: refresh only while OPEN; a decided item is final.
        val existing = byDocument(documentId, tenantId, firmId)!!
        if (!existing.status.isOpen) return existing
        jdbc.update(
            "UPDATE tenant_common.document_review_queue SET " +
                "original_filename = :filename, document_type = :docType, category = :category, " +
                "metadata = :metadata, classification_confidence = :classConfidence, " +
                "client_matching_confidence = :matchConfidence, suggested_client_id = :suggestedClient, " +
                "review_reason = :reviewReason, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND document_id = :documentId",
            params
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /** PENDING → IN_REVIEW (a reviewer claims the item). */
    fun claim(documentId: String, tenantId: String, firmId: String, reviewerUserId: String): QueueRow {
        val affected = updateStatus(
            "UPDATE tenant_common.document_review_queue SET status = 'IN_REVIEW', " +
                "reviewer_user_id = :reviewer, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "AND status = 'PENDING'",
            documentId, tenantId, firmId,
            listOf("reviewer" to UuidBinds.bind(reviewerUserId))
        )
        if (affected == 0) throw InvalidReviewStateException(
            "cannot claim: item is not PENDING (already in review or decided)"
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /**
     * A reviewer's final decision (§5). Transitions out of an OPEN state
     * only — APPROVED / CORRECTED / REJECTED; an item that is already
     * decided is immutable to the pipeline and to a second reviewer
     * (re-deciding requires the item to be re-enqueued by a fresh
     * classification occurrence, out of scope here).
     *
     * The corrected classification fields and the assigned client are
     * recorded on the row (the correction ITSELF is the audit payload —
     * the shared audit chain additionally seals the decision, §5.9).
     */
    fun recordDecision(
        documentId: String,
        tenantId: String,
        firmId: String,
        decision: ReviewStatus,
        reviewerUserId: String,
        assignedClientId: String?,
        assignedDocumentType: String?,
        assignedCategory: String?,
        reviewNotes: String?
    ): QueueRow {
        require(decision.isDecided) { "recordDecision requires a decided status, got $decision" }
        val affected = jdbc.update(
            "UPDATE tenant_common.document_review_queue SET " +
                "status = :status, assigned_client_id = :assignedClient, " +
                "assigned_document_type = :assignedType, assigned_category = :assignedCategory, " +
                "reviewer_user_id = :reviewer, review_notes = :notes, " +
                "reviewed_at = :now, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "AND status IN ('PENDING','IN_REVIEW')",
            MapSqlParameterSource()
                .addValue("status", decision.name)
                .addValue("assignedClient", UuidBinds.bind(assignedClientId))
                .addValue("assignedType", assignedDocumentType)
                .addValue("assignedCategory", assignedCategory)
                .addValue("reviewer", UuidBinds.bind(reviewerUserId))
                .addValue("notes", reviewNotes)
                .addValue("now", java.sql.Timestamp.from(Instant.now()))
                .addValue("tenantId", UuidBinds.bind(tenantId))
                .addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId))
        )
        if (affected == 0) throw InvalidReviewStateException(
            "cannot decide: item is not open (already APPROVED/CORRECTED/REJECTED or absent)"
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /** Read one item, scoped to (tenant, firm). */
    fun byDocument(documentId: String, tenantId: String, firmId: String): QueueRow? {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but read targets '$tenantId' — refusing a cross-tenant read"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        return jdbc.query(
            "SELECT * FROM tenant_common.document_review_queue " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId",
            params, rowMapper
        ).singleOrNull()
    }

    /**
     * The staff worklist (§5.1 "Listing pending review documents"): items
     * for the acting firm in the given states (default PENDING+IN_REVIEW),
     * oldest first.
     */
    /**
     * The reviewer's object-tier scope on a queue listing. [files] is the
     * reviewer's permitted CLIENT FILES (null = `*` wildcard, the admin
     * bypass that scopes nothing; an empty set = no client-file grants).
     * Two document tiers get different treatment:
     *
     *  - **Client-file documents** (`files.client_file_id` set): visible only
     *    when the client file is in [files] — the object-tier grant gate.
     *  - **General Inbox documents** (`files.client_file_id IS NULL`):
     *    FIRM-LEVEL — they have no client file, so no object grant applies;
     *    the inbox model core-app's tray enforces is active account +
     *    firm ownership (`DocumentOpsService.requireInboxAccess`). A
     *    reviewer who passed the review capability gate sees their firm's
     *    inbox rows with or without client-file grants — otherwise the
     *    REVIEW_REQUIRED / UNMATCHED items that every inbox upload flows
     *    into would be invisible in the staff worklist for any
     *    grant-scoped reviewer, even though they sit in the same firm's
     *    General Inbox tray. The clause stays tenant- AND firm-scoped, so
     *    another firm's inbox rows never leak.
     */
    private fun fileScope(files: Set<String>?, params: MapSqlParameterSource): String {
        if (files == null) return "1=1"
        if (files.isEmpty())
            return "document_id IN (SELECT f.id FROM tenant_common.files f WHERE f.tenant_id=:tenantId " +
                "AND f.firm_id=:firmId AND f.deleted_at IS NULL AND f.client_file_id IS NULL)"
        params.addValue("allowedFiles", files.map { UuidBinds.bind(it) })
        return "document_id IN (SELECT f.id FROM tenant_common.files f WHERE f.tenant_id=:tenantId " +
            "AND f.firm_id=:firmId AND f.deleted_at IS NULL AND " +
            "(f.client_file_id IS NULL OR f.client_file_id IN (:allowedFiles)))"
    }

    fun list(statuses: Set<ReviewStatus>, firmId: String, limit: Int = 100, allowedFiles: Set<String>? = null): List<QueueRow> {
        val bound = requireTenant()
        val statusesList = if (statuses.isEmpty()) setOf(ReviewStatus.PENDING, ReviewStatus.IN_REVIEW) else statuses
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(bound))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("statuses", statusesList.map { it.name })
            .addValue("limit", limit.coerceIn(1, 500))
        return jdbc.query(
            "SELECT * FROM tenant_common.document_review_queue " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND status IN (:statuses) " +
                "AND ${fileScope(allowedFiles, params)} ORDER BY enqueued_at ASC, id ASC LIMIT :limit",
            params, rowMapper
        )
    }

    /** A page of queue rows + the total count that the page was cut from. */
    data class QueuePage(
        val rows: List<QueueRow>,
        val total: Int,
        val page: Int,
        val size: Int
    )

    /**
     * The paged, filterable worklist (§5.1) — the REST surface's listing.
     *
     * Filters are ANDed onto the tenant+firm scoping (fail-closed: a wrong or
     * absent WHERE returns zero rows, the same second layer as [list]):
     *  - [statuses]     empty ⇒ PENDING+IN_REVIEW (the open worklist)
     *  - [search]       `original_filename` or `document_type` ILIKE %search%
     *  - [docType]      exact `document_type`
     *  - [category]     exact `category`
     *  - [client]       the suggested OR assigned client id
     *  - [minConfidence] either confidence scale ≥ it (the two stay separate)
     *  - [from]/[to]    `enqueued_at` range
     *
     * `total` is the row count for the SAME filter (so the UI pages against
     * the filtered set, not the whole firm); the row query then applies
     * `LIMIT/OFFSET` with the page bounds. Plain SQL only, exactly as
     * [list] — portable across H2-PostgreSQL and PostgreSQL.
     */
    fun listPage(
        statuses: Set<ReviewStatus>,
        firmId: String,
        search: String?,
        docType: String?,
        category: String?,
        client: String?,
        reason: String?,
        minConfidence: Double?,
        from: Instant?,
        to: Instant?,
        page: Int,
        size: Int, allowedFiles: Set<String>? = null
    ): QueuePage {
        val bound = requireTenant()
        val statusesList = if (statuses.isEmpty()) setOf(ReviewStatus.PENDING, ReviewStatus.IN_REVIEW) else statuses
        val pageSize = size.coerceIn(1, 200)
        val pageNum = page.coerceIn(0, 9999)
        val offset = pageNum * pageSize

        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(bound))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("statuses", statusesList.map { it.name })
        val where = mutableListOf("tenant_id = :tenantId", "firm_id = :firmId", "status IN (:statuses)")
        search?.takeIf { it.isNotBlank() }?.let {
            params.addValue("search", "%$it%")
            where += "(original_filename ILIKE :search OR document_type ILIKE :search)"
        }
        docType?.takeIf { it.isNotBlank() }?.let {
            params.addValue("docType", it)
            where += "document_type = :docType"
        }
        category?.takeIf { it.isNotBlank() }?.let {
            params.addValue("category", it)
            where += "category = :category"
        }
        client?.takeIf { it.isNotBlank() }?.let {
            params.addValue("client", UuidBinds.bind(it))
            where += "(suggested_client_id = :client OR assigned_client_id = :client)"
        }
        reason?.takeIf { it.isNotBlank() }?.let {
            params.addValue("reason", "%$it%")
            where += "review_reason ILIKE :reason"
        }
        minConfidence?.let {
            params.addValue("minConfidence", it)
            where += "(COALESCE(classification_confidence, 0) >= :minConfidence " +
                "OR COALESCE(client_matching_confidence, 0) >= :minConfidence)"
        }
        from?.let {
            params.addValue("from", java.sql.Timestamp.from(it))
            where += "enqueued_at >= :from"
        }
        to?.let {
            params.addValue("to", java.sql.Timestamp.from(it))
            where += "enqueued_at <= :to"
        }
        where += fileScope(allowedFiles, params)
        val whereClause = where.joinToString(" AND ")

        val total = jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE $whereClause",
            params
        )["n"] as Number
        val rows = jdbc.query(
            "SELECT * FROM tenant_common.document_review_queue WHERE $whereClause " +
                "ORDER BY enqueued_at ASC, id ASC LIMIT :limit OFFSET :offset",
            params.addValue("limit", pageSize).addValue("offset", offset),
            rowMapper
        )
        return QueuePage(rows = rows, total = total.toInt(), page = pageNum, size = pageSize)
    }

    /** Row count per document — idempotency assertions. */
    fun rowCount(documentId: String): Int {
        requireTenant()
        val row = jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE document_id = :documentId",
            MapSqlParameterSource().addValue("documentId", UuidBinds.bind(documentId))
        )
        return (row["n"] as Number).toInt()
    }

    private fun updateStatus(
        sql: String, documentId: String, tenantId: String, firmId: String,
        extra: List<Pair<String, Any?>>
    ): Int {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but write targets '$tenantId' — refusing to mix tenants"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
            .addValue("now", java.sql.Timestamp.from(Instant.now()))
        extra.forEach { (k, v) -> params.addValue(k, v) }
        return jdbc.update(sql, params)
    }

    private fun baseParams(
        documentId: String, tenantId: String, firmId: String,
        originalFilename: String?, documentType: String?, category: String?,
        metadataJson: String, classConfidence: Double?, matchConfidence: Double?,
        suggestedClientId: String?, reviewReason: String?
    ) = MapSqlParameterSource()
        .addValue("id", UUID.randomUUID())
        .addValue("tenantId", UuidBinds.bind(tenantId))
        .addValue("firmId", UuidBinds.bind(firmId))
        .addValue("documentId", UuidBinds.bind(documentId))
        .addValue("filename", originalFilename)
        .addValue("docType", documentType)
        .addValue("category", category)
        .addValue("metadata", metadataJson, java.sql.Types.OTHER)
        .addValue("classConfidence", classConfidence)
        .addValue("matchConfidence", matchConfidence)
        .addValue("suggestedClient", UuidBinds.bind(suggestedClientId))
        .addValue("reviewReason", reviewReason)
        .addValue("now", java.sql.Timestamp.from(Instant.now()))

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "DocumentReviewQueueStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** A review-queue row; the metadata snapshot JSON stays raw. */
    data class QueueRow(
        val id: String,
        val documentId: String,
        val tenantId: String,
        val firmId: String,
        val originalFilename: String?,
        val documentType: String?,
        val category: String?,
        val metadataJson: String,
        val classificationConfidence: Double?,
        val clientMatchingConfidence: Double?,
        val suggestedClientId: String?,
        val reviewReason: String?,
        val status: ReviewStatus,
        val assignedClientId: String?,
        val assignedDocumentType: String?,
        val assignedCategory: String?,
        val reviewerUserId: String?,
        val reviewNotes: String?,
        val enqueuedAt: Instant?,
        val reviewedAt: Instant?,
        val updatedAt: Instant?
    )
}

/**
 * Thrown when a review operation targets a queue item in a state that does
 * not permit it (e.g. deciding an already-decided item). Fail-closed, so a
 * racing second reviewer never silently overwrites the first decision.
 */
class InvalidReviewStateException(message: String) : IllegalStateException(message)
