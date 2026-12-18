package com.haawks.capture.store

import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * JDBC persistence for `tenant_common.document_classification` rows — one
 * row per (tenant, document), latest-wins on re-processing (re-OCR or a
 * re-classification refreshes the SAME row, §7 "Processing is idempotent").
 *
 * Portability: plain SQL only (no `ON CONFLICT`, no `RETURNING`), exactly as
 * [ProcessingJobStore] and [DocumentMetadataStore]: the idempotent upsert is
 * a plain `INSERT` under UNIQUE(tenant_id, document_id); a concurrent or
 * replayed event violates the constraint (SQLState 23505 on BOTH PostgreSQL
 * and H2) and the row is refreshed in place instead.
 *
 * Every read/write is scoped by the acting [TenantContext] AND the
 * `tenant_id`/`firm_id` columns; on PostgreSQL RLS (ENABLE + FORCE, V3
 * policy) is the independent second layer → fail-closed.
 */
class DocumentClassificationStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<ClassificationRow> =
        RowMapper { rs, _ ->
            ClassificationRow(
                documentId = rs.getString("document_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                ocrEventId = rs.getString("ocr_event_id"),
                documentType = rs.getString("document_type"),
                category = rs.getString("category"),
                classificationStatus = rs.getString("classification_status"),
                classificationConfidence = rs.getBigDecimal("classification_confidence")?.toDouble(),
                matchingStatus = rs.getString("matching_status"),
                matchedClientId = rs.getString("matched_client_id"),
                matchingConfidence = rs.getBigDecimal("matching_confidence")?.toDouble(),
                resultJson = rs.getString("result"),
                documentExcerpt = rs.getString("document_excerpt"),
                errors = rs.getString("errors"),
                processedAt = rs.getTimestamp("processed_at")?.toInstant(),
                updatedAt = rs.getTimestamp("updated_at")?.toInstant()
            )
        }

    /**
     * Idempotent per document: first occurrence inserts, a replayed /
     * re-processed event refreshes the row in place (latest-wins).
     */
    fun upsert(
        documentId: String,
        tenantId: String,
        firmId: String,
        ocrEventId: String?,
        documentType: String?,
        category: String?,
        classificationStatus: String,
        classificationConfidence: Double?,
        matchingStatus: String,
        matchedClientId: String?,
        matchingConfidence: Double?,
        resultJson: String,
        documentExcerpt: String?,
        errors: String?
    ): ClassificationRow {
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
            .addValue("documentType", documentType)
            .addValue("category", category)
            .addValue("classStatus", classificationStatus)
            .addValue("classConfidence", classificationConfidence)
            .addValue("matchStatus", matchingStatus)
            .addValue("matchedClient", UuidBinds.bind(matchedClientId))
            .addValue("matchConfidence", matchingConfidence)
            .addValue("result", resultJson, java.sql.Types.OTHER)
            .addValue("excerpt", documentExcerpt)
            .addValue("errors", errors)
            .addValue("now", now)
        val inserted = try {
            jdbc.update(
                "INSERT INTO tenant_common.document_classification " +
                    "(id, tenant_id, firm_id, document_id, ocr_event_id, document_type, category, " +
                    " classification_status, classification_confidence, matching_status, matched_client_id, " +
                    " matching_confidence, result, document_excerpt, errors, processed_at, updated_at) " +
                    "VALUES (:id, :tenantId, :firmId, :documentId, :ocrEventId, :documentType, :category, " +
                    " :classStatus, :classConfidence, :matchStatus, :matchedClient, :matchConfidence, " +
                    " :result, :excerpt, :errors, :now, :now)",
                params
            ) == 1
        } catch (_: org.springframework.dao.DuplicateKeyException) {
            false
        }
        return if (inserted) {
            byDocument(documentId, tenantId, firmId)!!
        } else {
            jdbc.update(
                "UPDATE tenant_common.document_classification SET " +
                    "ocr_event_id = :ocrEventId, document_type = :documentType, category = :category, " +
                    "classification_status = :classStatus, classification_confidence = :classConfidence, " +
                    "matching_status = :matchStatus, matched_client_id = :matchedClient, " +
                    "matching_confidence = :matchConfidence, result = :result, document_excerpt = :excerpt, " +
                    "errors = :errors, processed_at = :now, updated_at = :now " +
                    "WHERE tenant_id = :tenantId AND document_id = :documentId",
                params
            )
            byDocument(documentId, tenantId, firmId)!!
        }
    }

    /** Read the document's classification row, scoped to (tenant, firm). */
    fun byDocument(documentId: String, tenantId: String, firmId: String): ClassificationRow? {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but read targets '$tenantId' — refusing a cross-tenant read"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        return jdbc.query(
            "SELECT * FROM tenant_common.document_classification " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId",
            params, rowMapper
        ).singleOrNull()
    }

    /** Count of rows for a document — 0/1/≥2 assertions in the idempotency tests. */
    fun rowCount(documentId: String): Int {
        requireTenant()
        val row = jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_classification WHERE document_id = :documentId",
            MapSqlParameterSource().addValue("documentId", UuidBinds.bind(documentId))
        )
        return (row["n"] as Number).toInt()
    }

    /**
     * V10 lost-event recovery claim: every LIVE classified document that has
     * NO confidence row — i.e. the `DOCUMENT_CLASSIFIED` event (or the whole
     * confidence stage) was lost. An uncertain document that never got
     * scored MUST still reach the review queue, so such a row is a pipeline
     * defect the drain re-scores, not a terminal state (observed live
     * 2026-12-10: an UNMATCHED classification row with no confidence row and
     * no queue item).
     *
     * Tenant-LESS (scheduler-thread drain — see [DocumentConfidenceStore.claimUnfiledAutoProcessed]
     * for the D-017 posture): PostgreSQL uses the V10 SECURITY DEFINER
     * `claim_unscored_classified_docs` function; H2 runs the identical
     * portable SQL. The claim is READ-ONLY here (the confidence stage
     * remains the sole writer of `document_confidence`); a repeated claim
     * is a safe no-op once scored. Bounded by a LIVE `files` row so an
     * unscor-able document cannot loop the drain.
     *
     * The caller re-drives each claimed row through the CONFIDENCE stage's
     * entry point with a fresh synthetic [com.haawks.capture.event.DocumentClassifiedEvent]
     * (the row's own stored statuses — the pointer event carries pointers,
     * not payloads, so a real event is never needed to recover).
     */
    fun claimUnscoredClassified(maxRows: Int): List<UnscoredClassified> {
        check(TenantContext.tenantId() == null) {
            "claimUnscoredClassified is a tenant-LESS drain claim — refusing a bound context"
        }
        if (!nativeClaimAvailable) return claimUnscoredClassifiedPortable(maxRows)

        // V10 signature: INTEGER — a Long bind does not resolve the function.
        return jdbc.query(
            "SELECT d_tenant_id AS tenant_id, d_firm_id AS firm_id, " +
                "d_document_id AS document_id, d_ocr_event_id AS ocr_event_id, " +
                "d_classification_status AS classification_status, " +
                "d_matching_status AS matching_status " +
                "FROM tenant_common.claim_unscored_classified_docs(:maxRows)",
            MapSqlParameterSource().addValue("maxRows", maxRows),
            { rs, _ ->
                UnscoredClassified(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    ocrEventId = rs.getString("ocr_event_id"),
                    classificationStatus = rs.getString("classification_status"),
                    matchingStatus = rs.getString("matching_status")
                )
            }
        )
    }

    /** H2-only portable edition of [claimUnscoredClassified]. */
    private fun claimUnscoredClassifiedPortable(maxRows: Int): List<UnscoredClassified> =
        jdbc.query(
            "SELECT cls.tenant_id AS tenant_id, cls.firm_id AS firm_id, " +
                "cls.document_id AS document_id, cls.ocr_event_id AS ocr_event_id, " +
                "cls.classification_status AS classification_status, " +
                "cls.matching_status AS matching_status " +
                "FROM tenant_common.document_classification cls " +
                "WHERE NOT EXISTS (SELECT 1 FROM tenant_common.document_confidence cf " +
                "                   WHERE cf.tenant_id = cls.tenant_id AND cf.document_id = cls.document_id) " +
                "  AND EXISTS (SELECT 1 FROM tenant_common.files f " +
                "              WHERE f.id = cls.document_id AND f.tenant_id = cls.tenant_id " +
                "                AND f.firm_id = cls.firm_id AND f.deleted_at IS NULL) " +
                "ORDER BY cls.processed_at, cls.document_id " +
                "LIMIT :maxRows",
            MapSqlParameterSource().addValue("maxRows", maxRows),
            { rs, _ ->
                UnscoredClassified(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    ocrEventId = rs.getString("ocr_event_id"),
                    classificationStatus = rs.getString("classification_status"),
                    matchingStatus = rs.getString("matching_status")
                )
            }
        )

    /** A V10 lost-event claim row (no tenant binding — the caller binds it). */
    data class UnscoredClassified(
        val tenantId: String,
        val firmId: String,
        val documentId: String,
        val ocrEventId: String?,
        val classificationStatus: String?,
        val matchingStatus: String?
    )

    /**
     * V14 stranded-capture recovery claim: every LIVE `files` row that ENTERED
     * the processing pipeline (a `document_processing_jobs` row reached
     * PROCESSED — the OCR-off strand — or terminal FAILED — the OCR engine
     * failed) but has NO `document_classification` row yet, so the downstream
     * classification → confidence → Staff Review Queue chain never ran for it.
     *
     * Tenant-LESS (scheduler-thread drain — the D-017 posture, mirroring
     * [claimUnscoredClassified]): PostgreSQL uses the V14 SECURITY DEFINER
     * `claim_unclassified_captured_docs` function; H2 runs the identical
     * portable SQL. READ-ONLY (the classification / confidence stages remain
     * the sole writers of their tables; the re-drive's upserts are
     * idempotent); a repeated claim is a safe no-op once the document has a
     * classification row. Bounded by a LIVE `files` row (soft-deleted docs
     * are not re-driven). In-flight QUEUED / PROCESSING jobs are excluded —
     * a healthy worker is still doing the job.
     */
    fun claimUnclassifiedCaptured(maxRows: Int): List<UnclassifiedCaptured> {
        check(TenantContext.tenantId() == null) {
            "claimUnclassifiedCaptured is a tenant-LESS drain claim — refusing a bound context"
        }
        if (!nativeStrandedClaimAvailable) return claimUnclassifiedCapturedPortable(maxRows)

        // V14 signature: INTEGER — a Long bind does not resolve the function.
        return jdbc.query(
            "SELECT d_tenant_id AS tenant_id, d_firm_id AS firm_id, " +
                "d_document_id AS document_id, d_client_file_id AS client_file_id, " +
                "d_last_error AS last_error " +
                "FROM tenant_common.claim_unclassified_captured_docs(:maxRows)",
            MapSqlParameterSource().addValue("maxRows", maxRows),
            { rs, _ ->
                UnclassifiedCaptured(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    clientFileId = rs.getString("client_file_id"),
                    lastError = rs.getString("last_error")
                )
            }
        )
    }

    /** H2-only portable edition of [claimUnclassifiedCaptured]. */
    private fun claimUnclassifiedCapturedPortable(maxRows: Int): List<UnclassifiedCaptured> =
        jdbc.query(
            "SELECT f.tenant_id AS tenant_id, f.firm_id AS firm_id, " +
                "f.id AS document_id, f.client_file_id AS client_file_id, " +
                "(SELECT j.last_error " +
                "   FROM tenant_common.document_processing_jobs j " +
                "   WHERE j.tenant_id = f.tenant_id AND j.document_id = f.id " +
                "     AND j.status = 'FAILED' AND j.last_error IS NOT NULL " +
                "   ORDER BY j.finished_at DESC, j.id DESC " +
                "   LIMIT 1) AS last_error " +
                "FROM tenant_common.files f " +
                "WHERE f.deleted_at IS NULL " +
                "  AND EXISTS (SELECT 1 FROM tenant_common.document_processing_jobs j " +
                "              WHERE j.tenant_id = f.tenant_id AND j.document_id = f.id " +
                "                AND j.status IN ('PROCESSED','FAILED')) " +
                "  AND NOT EXISTS (SELECT 1 FROM tenant_common.document_classification c " +
                "                  WHERE c.tenant_id = f.tenant_id AND c.document_id = f.id) " +
                "ORDER BY f.uploaded_at, f.id " +
                "LIMIT :maxRows",
            MapSqlParameterSource().addValue("maxRows", maxRows),
            { rs, _ ->
                UnclassifiedCaptured(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    clientFileId = rs.getString("client_file_id"),
                    lastError = rs.getString("last_error")
                )
            }
        )

    /** A V14 stranded-capture claim row (no tenant binding — the caller binds it).
     *  [lastError] is the most recent FAILED job's reason, when one exists —
     *  the drain surfaces it on the document so the review-queue item carries
     *  a clear error message; null for the OCR-off (PROCESSED) strand. */
    data class UnclassifiedCaptured(
        val tenantId: String,
        val firmId: String,
        val documentId: String,
        val clientFileId: String?,
        val lastError: String? = null
    )

    /** One-shot capability probe for the V10 `claim_unscored_classified_docs`
     *  function (present on migrated PostgreSQL, absent on H2) — the same
     *  lazy, swallowed, cached probe as [DocumentConfidenceStore]'s. */
    private val nativeClaimAvailable: Boolean by lazy {
        try {
            val row = jdbc.queryForMap(
                "SELECT COUNT(*) AS c FROM information_schema.routines " +
                    "WHERE routine_schema = 'tenant_common' " +
                    "AND routine_name = 'claim_unscored_classified_docs'",
                MapSqlParameterSource()
            )
            row["c"] != null && (row["c"] as Number).toLong() > 0
        } catch (_: Exception) {
            false
        }
    }

    /** V14 probe for `claim_unclassified_captured_docs` (SECURITY DEFINER
     *  on migrated PostgreSQL, absent on H2) — same lazy/swallowed posture. */
    private val nativeStrandedClaimAvailable: Boolean by lazy {
        try {
            val row = jdbc.queryForMap(
                "SELECT COUNT(*) AS c FROM information_schema.routines " +
                    "WHERE routine_schema = 'tenant_common' " +
                    "AND routine_name = 'claim_unclassified_captured_docs'",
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
            "DocumentClassificationStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** A `tenant_common.document_classification` row; JSON + excerpt stay raw. */
    data class ClassificationRow(
        val documentId: String,
        val tenantId: String,
        val firmId: String,
        val ocrEventId: String?,
        val documentType: String?,
        val category: String?,
        val classificationStatus: String?,
        val classificationConfidence: Double?,
        val matchingStatus: String?,
        val matchedClientId: String?,
        val matchingConfidence: Double?,
        val resultJson: String,
        val documentExcerpt: String?,
        val errors: String?,
        val processedAt: Instant?,
        val updatedAt: Instant?
    )
}
