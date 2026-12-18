package com.haawks.capture.filing

import com.haawks.capture.store.UuidBinds
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * Filing states — NEW pipeline states on `document_filing`, NOT the V28
 * document-lifecycle statuses on `files.status` (§14 "do not change existing
 * V28 document lifecycle statuses").
 *
 *  - [PENDING]   — approved, placement not yet run (auto-file off or not triggered).
 *  - [FILING]    — a placement attempt is in flight.
 *  - [FILIED]    — placed; re-filing is a no-op (idempotent, §7).
 *  - [FAILED]    — last attempt failed; [lastError] carries the reason; safe retry.
 *  - [EXCEPTION] — destination undeterminable (no financial year, …): not
 *                  guessed (§12); a correction can supply the input, then retry.
 */
enum class FilingStatus {
    PENDING, FILING, FILIED, FAILED, EXCEPTION;

    val isTerminal: Boolean get() = this == FILIED
    /** States a retry may re-enter (a FILIED document is never re-moved). */
    val isRetryable: Boolean get() = this == FAILED || this == EXCEPTION || this == PENDING
}

/** How a filing happened (§6 "filing method" provenance). */
enum class FilingMethod {
    /** Triggered by unattended high-confidence auto-filing. */
    AUTO,
    /** A staff member approved/corrected the destination or explicitly retried it. */
    STAFF_ASSISTED,
    /** A manual retry of a FAILED / EXCEPTION record. */
    MANUAL_RETRY
}

/**
 * JDBC persistence for `tenant_common.document_filing` — one placement record
 * per (tenant, document). Two writers:
 *
 *  - [upsertPending] records the approval intent (a FILIED record is left
 *    alone — idempotent approval never re-files §7).
 *  - [transition] guards the state machine: only from a retryable state may
 *    a placement be attempted (PENDING/FILING/FAILED/EXCEPTION → FILING →
 *    FILIED/FAILED/EXCEPTION). A FILIED record is immutable to the pipeline
 *    and to a second trigger (§7 "prevent duplicate filing", "no duplicate
 *    records on retry").
 *
 * Portability: plain SQL, sibling-store conventions; every read/write scoped
 * by the acting [TenantContext] + `tenant_id`/`firm_id`; RLS (V6) is the
 * independent second layer on PostgreSQL.
 */
class FilingStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<FilingRow> =
        RowMapper { rs, _ ->
            FilingRow(
                documentId = rs.getString("document_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                clientId = rs.getString("client_id"),
                clientFileId = rs.getString("client_file_id"),
                finalFolderId = rs.getString("final_folder_id"),
                finalFolderPath = rs.getString("final_folder_path"),
                documentType = rs.getString("document_type"),
                category = rs.getString("category"),
                financialYear = rs.getString("financial_year"),
                method = rs.getString("method")?.let { FilingMethod.valueOf(it) },
                approvedBy = rs.getString("approved_by"),
                filedBy = rs.getString("filed_by"),
                originalFilename = rs.getString("original_filename"),
                originalStorageKey = rs.getString("original_storage_key"),
                capturedAt = rs.getTimestamp("captured_at")?.toInstant(),
                filedAt = rs.getTimestamp("filed_at")?.toInstant(),
                status = FilingStatus.valueOf(rs.getString("status")),
                lastError = rs.getString("last_error"),
                attempts = rs.getInt("attempts")
            )
        }

    /**
     * Record the approval intent (PENDING), refreshing the destination
     * fields. A FILIED record is returned untouched (idempotent — approval
     * never re-files, §7). Returns the current row.
     */
    fun upsertPending(
        documentId: String, tenantId: String, firmId: String,
        clientId: String?, clientFileId: String?,
        documentType: String?, category: String?,
        financialYear: String?,
        originalFilename: String?, originalStorageKey: String?,
        approvedBy: String?
    ): FilingRow {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for filing write" }
        val now = java.sql.Timestamp.from(Instant.now())
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
            .addValue("clientId", UuidBinds.bind(clientId))
            .addValue("clientFileId", UuidBinds.bind(clientFileId))
            .addValue("documentType", documentType).addValue("category", category)
            .addValue("financialYear", financialYear)
            .addValue("originalFilename", originalFilename)
            .addValue("originalStorageKey", originalStorageKey)
            .addValue("approvedBy", UuidBinds.bind(approvedBy))
            .addValue("now", now)
        val inserted = try {
            jdbc.update(
                "INSERT INTO tenant_common.document_filing " +
                    "(id, tenant_id, firm_id, document_id, client_id, client_file_id, document_type, " +
                    " category, financial_year, original_filename, original_storage_key, approved_by, " +
                    " status, created_at, updated_at) " +
                    "VALUES (:id, :tenantId, :firmId, :documentId, :clientId, :clientFileId, " +
                    " :documentType, :category, :financialYear, :originalFilename, :originalStorageKey, " +
                    " :approvedBy, 'PENDING', :now, :now)",
                params.addValue("id", UUID.randomUUID())
            ) == 1
        } catch (_: org.springframework.dao.DuplicateKeyException) {
            false
        }
        if (inserted) return byDocument(documentId, tenantId, firmId)!!

        // Existing record: refresh the destination fields ONLY while the
        // record is retryable (PENDING / FAILED / EXCEPTION). A FILIED record
        // is final (no re-file, §7) and a FILING record is in flight —
        // neither is clobbered by an approval-intent refresh.
        val existing = byDocument(documentId, tenantId, firmId)!!
        if (existing.status == FilingStatus.FILING || existing.status.isTerminal) return existing
        jdbc.update(
            "UPDATE tenant_common.document_filing SET " +
                "client_id = :clientId, client_file_id = :clientFileId, " +
                "document_type = :documentType, category = :category, " +
                "financial_year = :financialYear, approved_by = :approvedBy, status = 'PENDING', " +
                "updated_at = :now " +
                "WHERE tenant_id = :tenantId AND document_id = :documentId " +
                "AND status IN ('PENDING','FAILED','EXCEPTION')",
            params
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /** PENDING / FAILED / EXCEPTION / FILING → FILING (start an attempt). */
    fun beginFiling(documentId: String, tenantId: String, firmId: String): FilingRow {
        val affected = jdbc.update(
            "UPDATE tenant_common.document_filing SET status = 'FILING', updated_at = :now " +
                "WHERE tenant_id = :tenantId AND document_id = :documentId AND status <> 'FILIED'",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("documentId", UuidBinds.bind(documentId))
                .addValue("now", java.sql.Timestamp.from(Instant.now()))
        )
        if (affected == 0) throw InvalidFilingStateException(
            "cannot begin filing: no open filing record (or it is already FILIED) for document $documentId"
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /** FILING → FILIED (a placement succeeded). */
    fun markFilled(
        documentId: String, tenantId: String, firmId: String,
        finalFolderId: String, finalFolderPath: String,
        method: FilingMethod, filedBy: String?
    ): FilingRow {
        val affected = jdbc.update(
            "UPDATE tenant_common.document_filing SET status = 'FILIED', " +
                "final_folder_id = :folderId, final_folder_path = :folderPath, " +
                "method = :method, filed_by = :filedBy, filed_at = :now, last_error = NULL, " +
                "attempts = attempts + 1, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND document_id = :documentId AND status = 'FILING'",
            MapSqlParameterSource()
                .addValue("folderId", UuidBinds.bind(finalFolderId)).addValue("folderPath", finalFolderPath)
                .addValue("method", method.name).addValue("filedBy", UuidBinds.bind(filedBy))
                .addValue("now", java.sql.Timestamp.from(Instant.now()))
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("documentId", UuidBinds.bind(documentId))
        )
        if (affected == 0) throw InvalidFilingStateException(
            "cannot mark FILIED: document $documentId is not mid-filing (a concurrent writer won)"
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /** FILING → FAILED / EXCEPTION with a reason (§8 "no false success"). */
    fun markFailed(
        documentId: String, tenantId: String, firmId: String,
        status: FilingStatus, reason: String, method: FilingMethod,
        finalFolderId: String? = null, finalFolderPath: String? = null
    ): FilingRow {
        require(status == FilingStatus.FAILED || status == FilingStatus.EXCEPTION) {
            "markFailed requires FAILED or EXCEPTION, got $status"
        }
        val affected = jdbc.update(
            "UPDATE tenant_common.document_filing SET status = :status, last_error = :reason, " +
                "final_folder_id = COALESCE(:folderId, final_folder_id), " +
                "final_folder_path = COALESCE(:folderPath, final_folder_path), " +
                "method = :method, attempts = attempts + 1, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND document_id = :documentId AND status = 'FILING'",
            MapSqlParameterSource()
                .addValue("status", status.name).addValue("reason", reason)
                .addValue("folderId", UuidBinds.bind(finalFolderId)).addValue("folderPath", finalFolderPath)
                .addValue("method", method.name)
                .addValue("now", java.sql.Timestamp.from(Instant.now()))
                .addValue("tenantId", UuidBinds.bind(tenantId)).addValue("documentId", UuidBinds.bind(documentId))
        )
        if (affected == 0) throw InvalidFilingStateException(
            "cannot mark $status: document $documentId is not mid-filing (a concurrent writer won)"
        )
        return byDocument(documentId, tenantId, firmId)!!
    }

    /**
     * Re-open a retryable record's attempt budget: `attempts = 0` for a
     * FAILED / EXCEPTION record, WITHOUT touching status / last_error / any
     * destination field. The V10 auto-file drain's retry bound
     * (`attempts < maxAttempts`) then claims the document again, so a
     * correction that makes the destination determinable completes the
     * filing on the next drain tick — without waiting for new uploads.
     * A FILIED / PENDING / FILING record is not re-opened (0 rows).
     * Returns the number of rows reset.
     */
    fun resetAttempts(documentId: String, tenantId: String, firmId: String): Int {
        val affected = jdbc.update(
            "UPDATE tenant_common.document_filing SET attempts = 0, updated_at = :now " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId " +
                "AND status IN ('FAILED','EXCEPTION')",
            MapSqlParameterSource()
                .addValue("now", java.sql.Timestamp.from(Instant.now()))
                .addValue("tenantId", UuidBinds.bind(tenantId))
                .addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId))
        )
        return affected
    }

    /** Read the record for a document, scoped to (tenant, firm). */
    fun byDocument(documentId: String, tenantId: String, firmId: String): FilingRow? {
        val bound = requireTenant()
        require(bound == tenantId) { "TenantContext mismatch for filing read" }
        return jdbc.query(
            "SELECT * FROM tenant_common.document_filing " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND document_id = :documentId",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId))
                .addValue("firmId", UuidBinds.bind(firmId))
                .addValue("documentId", UuidBinds.bind(documentId)),
            rowMapper
        ).singleOrNull()
    }

    /** Row count per document — idempotency assertions. */
    fun rowCount(documentId: String): Int {
        requireTenant()
        val row = jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_filing WHERE document_id = :documentId",
            MapSqlParameterSource().addValue("documentId", UuidBinds.bind(documentId))
        )
        return (row["n"] as Number).toInt()
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "FilingStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** A `tenant_common.document_filing` row. */
    data class FilingRow(
        val documentId: String,
        val tenantId: String,
        val firmId: String,
        val clientId: String?,
        val clientFileId: String?,
        val finalFolderId: String?,
        val finalFolderPath: String?,
        val documentType: String?,
        val category: String?,
        val financialYear: String?,
        val method: FilingMethod?,
        val approvedBy: String?,
        val filedBy: String?,
        val originalFilename: String?,
        val originalStorageKey: String?,
        val capturedAt: Instant?,
        val filedAt: Instant?,
        val status: FilingStatus,
        val lastError: String?,
        val attempts: Int
    )
}

/** A filing operation targeted a record in a state that does not permit it. */
class InvalidFilingStateException(message: String) : IllegalStateException(message)
