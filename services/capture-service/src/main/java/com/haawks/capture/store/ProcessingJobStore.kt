package com.haawks.capture.store

import com.haawks.capture.domain.ProcessingStatus
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * JDBC persistence for [ProcessingJob] rows in
 * `tenant_common.document_processing_jobs`.
 *
 * Portability: the SQL here is plain (no `SKIP LOCKED`, no `UPDATE…RETURNING`)
 * so the same code runs against PostgreSQL (prod/dev) and H2-in-PostgreSQL-mode
 * (tests, where the RLS/GUC layer simply does not apply).
 *
 * Design notes:
 *  - Every row read/write is scoped by [TenantContext.tenantId] (the bound
 *    tenant) AND the explicit `tenant_id`/`firm_id` columns — with PostgreSQL
 *    RLS a second, independent layer enforces the same bound, so a bug that
 *    forgets the WHERE clause returns ZERO rows instead of leaking another
 *    tenant's jobs (fail-closed).
 *  - [insertIfAbsent] is the duplicate-prevention primitive: a plain
 *    `INSERT` under the UNIQUE(tenant_id, event_id) index. A replayed /
 *    concurrently-published event violates the constraint (SQLState 23505 on
 *    BOTH PostgreSQL and H2 — which is what makes this portable), and
 *    [org.springframework.dao.DuplicateKeyException] reports that as
 *    "already accepted" instead of a failure.
 *  - [claimJob] is the concurrency primitive: a single
 *    `UPDATE … WHERE status='QUEUED'` flips one row to PROCESSING. Two
 *    workers racing on the same eventId serialize on the row lock — the first
 *    wins (1 row updated), the second's `WHERE` no longer matches (0 rows) and
 *    loses. No `SKIP LOCKED` needed for correctness; correctness comes from
 *    the status guard.
 */
class ProcessingJobStore(
    private val jdbc: NamedParameterJdbcTemplate
) {
    private val rowMapper: RowMapper<ProcessingJob> =
        RowMapper { rs, _ ->
            ProcessingJob(
                eventId = rs.getString("event_id"),
                tenantId = rs.getString("tenant_id"),
                firmId = rs.getString("firm_id"),
                documentId = rs.getString("document_id"),
                clientFileId = rs.getString("client_file_id"),
                status = ProcessingStatus.valueOf(rs.getString("status")),
                retries = rs.getInt("retries"),
                lastError = rs.getString("last_error"),
                enqueuedAt = rs.getTimestamp("enqueued_at")?.toInstant(),
                startedAt = rs.getTimestamp("started_at")?.toInstant(),
                finishedAt = rs.getTimestamp("finished_at")?.toInstant(),
                expectedSha256 = rs.getString("expected_sha256"),
                verifiedSha256 = rs.getString("verified_sha256"),
                nextRetryAt = rs.getTimestamp("next_retry_at")?.toInstant()
            )
        }

        private val attemptRowMapper: RowMapper<ProcessingJobAttempt> =
            RowMapper { rs, _ ->
                ProcessingJobAttempt(
                    eventId = rs.getString("event_id"),
                    attemptNumber = rs.getInt("attempt_number"),
                    outcome = rs.getString("outcome"),
                    reason = rs.getString("reason"),
                    occurredAt = rs.getTimestamp("occurred_at")?.toInstant()
                )
            }

    sealed interface AcceptOutcome {
        /** A new job row was created; process it. */
        data class Inserted(
            val eventId: String,
            val tenantId: String,
            val firmId: String,
            val documentId: String,
            val clientFileId: String?,
            val enqueuedAt: Instant
        ) : AcceptOutcome

        /** An identical (tenant, eventId) row already existed — a duplicate. */
        object Duplicate : AcceptOutcome
    }

    /**
     * Accept a capture occurrence. Exactly-once by (tenant, eventId): a
     * plain `INSERT` under the UNIQUE(tenant_id, event_id) index; a
     * concurrent/replayed event violates the constraint and is reported as
     * [AcceptOutcome.Duplicate] (a `DuplicateKeyException` / SQLState 23505
     * on both PostgreSQL and H2) rather than double-processed. The caller
     * MUST have bound [TenantContext] to [tenantId] beforehand; the insert
     * is tenant-scoped both by that GUC (PostgreSQL RLS) and by the stored
     * column.
     */
    fun insertIfAbsent(
        eventId: String,
        tenantId: String,
        firmId: String,
        documentId: String,
        clientFileId: String?,
        enqueuedAt: Instant,
        expectedSha256: String? = null
    ): AcceptOutcome {
        val boundTenant = requireTenant()
        require(boundTenant == tenantId) {
            "TenantContext bound to '$boundTenant' but event targets '$tenantId' — refusing to mix tenants"
        }
        val params = MapSqlParameterSource()
            .addValue("id", UUID.randomUUID())
            .addValue("eventId", eventId)
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
            .addValue("clientFileId", UuidBinds.bind(clientFileId))
            .addValue("expectedSha", expectedSha256)
            .addValue("now", java.sql.Timestamp.from(enqueuedAt))
        return try {
            val affected = jdbc.update(
                "INSERT INTO tenant_common.document_processing_jobs " +
                    "(id, event_id, tenant_id, firm_id, document_id, client_file_id, expected_sha256, status, enqueued_at) " +
                    "VALUES (:id, :eventId, :tenantId, :firmId, :documentId, :clientFileId, :expectedSha, 'QUEUED', :now)",
                params
            )
            when (affected) {
                1 -> AcceptOutcome.Inserted(eventId, tenantId, firmId, documentId, clientFileId, enqueuedAt)
                else -> error("unexpected insert affected=$affected for event $eventId")
            }
        } catch (_: org.springframework.dao.DuplicateKeyException) {
            // Same (tenant_id, event_id) already accepted — a replayed or
            // concurrently-published event. SQLState 23505 on both backends,
            // so this is the portable duplicate signal.
            AcceptOutcome.Duplicate
        }
    }

    /**
     * Read a job back by its unique (tenant, event) key. `null` ⇒ absent.
     * Requires the acting [TenantContext] to be bound to [tenantId] — a
     * cross-tenant read is refused outright (the GUC/RLS layer enforces the
     * same on PostgreSQL; this makes H2 behave identically in tests).
     */
    fun byTenantAndEvent(tenantId: String, eventId: String): ProcessingJob? {
        val bound = requireTenant()
        require(bound == tenantId) {
            "TenantContext bound to '$bound' but read targeted '$tenantId' — refusing a cross-tenant read"
        }
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenantId))
            .addValue("eventId", eventId)
        return jdbc.query(
            "SELECT * FROM tenant_common.document_processing_jobs " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            params, rowMapper
        ).singleOrNull()
    }

    /**
     * Atomically claim a specific queued job: `UPDATE … WHERE status='QUEUED'`
     * → PROCESSING. Returns the claimed [ProcessingJob] when this caller won
     * the claim, or `null` when the job is already PROCESSING/PROCESSED/FAILED
     * (another worker owns it) — i.e. a concurrent no-op.
     *
     * V9 backoff gate: a QUEUED job in a delayed retry (`next_retry_at` in
     * the future) is NOT yet claimable — the same UPDATE matches zero rows, so
     * a backoff re-queue pauses for its delay instead of being re-driven
     * immediately.
     */
    fun claimJob(eventId: String): ProcessingJob? {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("eventId", eventId)
        val won = jdbc.update(
            "UPDATE tenant_common.document_processing_jobs " +
                "SET status = 'PROCESSING', started_at = NOW(), next_retry_at = NULL " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId AND status = 'QUEUED' " +
                "AND (next_retry_at IS NULL OR next_retry_at <= NOW())",
            params
        )
        if (won == 0) return null
        return byTenantAndEvent(tenant, eventId)
    }

    /**
     * Drain path: claim the oldest still-QUEUED job for the acting tenant
     * (optionally within one firm). A `SELECT … LIMIT 1` picks the candidate
     * event, then [claimJob]'s status guard (`WHERE status='QUEUED'`) is what
     * actually serializes two same-tenant workers on it: the winner flips it
     * to PROCESSING and the loser's UPDATE matches zero rows → `null`.
     * Returns the claimed job, or `null` when the queue for this tenant/firm
     * is empty or a racing worker just took the head.
     */
    fun claimNextQueuedJob(firmId: String?): ProcessingJob? {
        val tenant = requireTenant()
        val selectParams = MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenant))
        val firmClause = if (firmId != null) "AND firm_id = :firmId" else ""
        if (firmId != null) selectParams.addValue("firmId", UuidBinds.bind(firmId))
        // V9 backoff gate: skip QUEUED rows whose retry delay has not yet
        // elapsed (`next_retry_at` in the future); they are not claimable.
        val candidateEventIds: List<String> = jdbc.query(
            "SELECT event_id FROM tenant_common.document_processing_jobs " +
                "WHERE tenant_id = :tenantId $firmClause AND status = 'QUEUED' " +
                "AND (next_retry_at IS NULL OR next_retry_at <= NOW()) " +
                "ORDER BY enqueued_at ASC LIMIT 1",
            selectParams,
            { rs, _ -> rs.getString("event_id") },
        )
        val candidate = candidateEventIds.firstOrNull() ?: return null
        return claimJob(candidate)
    }

    /**
     * V9 backoff tick: claim QUEUED jobs whose retry delay has elapsed
     * (`next_retry_at <= now()`) WITHOUT an acting [TenantContext], so the
     * scheduled retry path re-drives them. Portable SQL (no PL/pgSQL) so it
     * behaves identically on PostgreSQL and H2; the claim flips each row
     * QUEUED → PROCESSING (clearing `next_retry_at`, re-stamping `started_at`)
     * under the same status guard [claimJob] uses, so a racing claimant loses
     * (0 rows). Crash-recovery (stale PROCESSING rows) stays on
     * [drainClaimStaleJobs] — this primitive only picks up scheduled retries.
     * Returns the claimed jobs (oldest first), each with its tenant/firm so
     * the caller can bind [TenantContext] and run the per-tenant path.
     */
    fun claimBackoffEligibleJobs(maxRows: Int): List<ProcessingJob> {
        val candidates: List<String> = jdbc.query(
            "SELECT event_id FROM tenant_common.document_processing_jobs " +
                "WHERE status = 'QUEUED' AND next_retry_at IS NOT NULL AND next_retry_at <= NOW() " +
                "ORDER BY enqueued_at, id " +
                "LIMIT ${maxRows.coerceAtLeast(1)}",
            MapSqlParameterSource(),
            { rs, _ -> rs.getString("event_id") }
        )
        val claimed = mutableListOf<ProcessingJob>()
        for (eventId in candidates) {
            // No tenant scoping on purpose (the scheduler thread owns no
            // tenant; Postgres RLS fails this read closed, so on a migrated
            // DB the H2-only portable path is the one that runs — matching
            // the drain runner's documented behaviour). The per-event status
            // guard serializes racers: winner flips 1 row, loser 0.
            val params = MapSqlParameterSource().addValue("eventId", eventId)
            val won = jdbc.update(
                "UPDATE tenant_common.document_processing_jobs " +
                    "SET status = 'PROCESSING', started_at = NOW(), next_retry_at = NULL " +
                    "WHERE event_id = :eventId AND status = 'QUEUED' " +
                    "AND next_retry_at IS NOT NULL AND next_retry_at <= NOW()",
                params
            )
            if (won > 0) {
                val read = MapSqlParameterSource().addValue("eventId", eventId)
                jdbc.query(
                    "SELECT * FROM tenant_common.document_processing_jobs WHERE event_id = :eventId",
                    read, rowMapper
                ).singleOrNull()?.let(claimed::add)
            }
        }
        return claimed
    }

    /**
     * D-017 cross-tenant drain claim: reclaim QUEUED jobs (or PROCESSING rows
     * whose `started_at` is older than [staleAfterMs] — a worker crashed
     * mid-job) WITHOUT an acting [TenantContext]. The scheduler thread owns
     * no tenant, and under RLS-FORCE a plain tenant-scoped scan fails closed
     * to zero rows (empty GUC) — which is why this primitive exists.
     *
     *  - PostgreSQL: the SECURITY DEFINER `tenant_common.claim_stale_capture_jobs`
     *    function (V7) performs the claim. Owned by haawks_migrator
     *    (BYPASSRLS), the bypass is scoped to exactly this function; the
     *    claim uses the SAME status guard as [claimJob] (single UPDATE,
     *    winner sees 1 row, a racing claimant sees 0), oldest first.
     *  - H2 (test profile — no PL/pgSQL): the identical rule in portable SQL
     *    (SELECT candidates → per-event status-guarded UPDATE). H2 has no
     *    RLS layer, so a tenant-less read is safe there; on Postgres the
     *    function branch is the only one that runs.
     *
     * The caller then binds [TenantContext] to each claimed row's tenant/firm
     * and runs the per-tenant processing path — the CLAIM crosses tenants,
     * all processing stays strictly tenant-scoped.
     *
     * Bind types matter: the function's signature is `(INTEGER, INTEGER)`,
     * so BOTH arguments are bound as 32-bit `Int`. A `Long` would be sent
     * to the server as INT8 and PostgreSQL would report
     * `function claim_stale_capture_jobs(bigint, bigint) does not exist`
     * (bigint→integer is not an implicit cast) — a live-E2E regression
     * caught this on 2026-12-08 even though the H2 tests (which use the
     * portable branch, no function) stay green.
     */
    fun drainClaimStaleJobs(maxRows: Int, staleAfterMs: Long): List<ProcessingJob> {
        if (!nativeClaimAvailable) return drainClaimStaleJobsPortable(maxRows, staleAfterMs)

        val params = MapSqlParameterSource()
            .addValue("maxRows", maxRows)
            // BOTH args must reach the server as 32-bit INTEGER (the
            // function's signature). A Long bind is sent as BIGINT and
            // fails function resolution — see the method KDoc.
            .addValue("staleAfterMs", staleAfterMs.toInt())
        // V8 names the function's output columns `d_*` (so the plpgsql
        // body has no column/variable shadowing); alias them back to the
        // names [rowMapper] reads.
        return jdbc.query(
            "SELECT d_event_id AS event_id, d_tenant_id AS tenant_id, " +
                "d_firm_id AS firm_id, d_document_id AS document_id, " +
                "d_client_file_id AS client_file_id, " +
                "d_expected_sha256 AS expected_sha256, d_verified_sha256 AS verified_sha256, " +
                "d_status AS status, d_retries AS retries, d_last_error AS last_error, " +
                "d_enqueued_at AS enqueued_at, d_started_at AS started_at, d_finished_at AS finished_at " +
                "FROM tenant_common.claim_stale_capture_jobs(:maxRows, :staleAfterMs)",
            params, rowMapper
        )
    }

    /** H2-only portable edition of [drainClaimStaleJobs] (tests have no PL/pgSQL). */
    private fun drainClaimStaleJobsPortable(maxRows: Int, staleAfterMs: Long): List<ProcessingJob> {
        val cutoff = java.sql.Timestamp.from(
            Instant.now().minus(staleAfterMs, java.time.temporal.ChronoUnit.MILLIS)
        )
        // V9 backoff gate: QUEUED rows mid-backoff (next_retry_at in the
        // future) are NOT eligible — only eligible QUEUED rows + stale
        // PROCESSING rows are reclaimable.
        val selectParams = MapSqlParameterSource().addValue("cutoff", cutoff)
        val candidates: List<String> = jdbc.query(
            "SELECT event_id FROM tenant_common.document_processing_jobs " +
                "WHERE (status = 'QUEUED' AND (next_retry_at IS NULL OR next_retry_at <= NOW())) " +
                "   OR (status = 'PROCESSING' AND started_at IS NOT NULL AND started_at < :cutoff) " +
                "ORDER BY enqueued_at, id",
            selectParams,
            { rs, _ -> rs.getString("event_id") }
        ).take(maxRows)
        val claimed = mutableListOf<ProcessingJob>()
        for (eventId in candidates) {
            // The same status guard [claimJob] uses: the winner's UPDATE
            // affects 1 row, a racing claimant's no longer matches → 0.
            val flipParams = MapSqlParameterSource()
                .addValue("eventId", eventId)
                .addValue("cutoff", cutoff)
            val won = jdbc.update(
                "UPDATE tenant_common.document_processing_jobs " +
                    "SET status = 'PROCESSING', started_at = NOW(), next_retry_at = NULL " +
                    "WHERE event_id = :eventId AND (" +
                    "   (status = 'QUEUED' AND (next_retry_at IS NULL OR next_retry_at <= NOW())) " +
                    "   OR (status = 'PROCESSING' AND started_at IS NOT NULL AND started_at < :cutoff)" +
                    ")",
                flipParams
            )
            if (won > 0) {
                val readParams = MapSqlParameterSource().addValue("eventId", eventId)
                jdbc.query(
                    "SELECT * FROM tenant_common.document_processing_jobs " +
                        "WHERE event_id = :eventId",
                    readParams, rowMapper
                ).singleOrNull()?.let(claimed::add)
            }
        }
        return claimed
    }

    /**
     * One-shot capability probe: is the V7 `claim_stale_capture_jobs`
     * SECURITY DEFINER function present? It is on a migrated PostgreSQL
     * schema and ABSENT on the H2 test profile (no PL/pgSQL) — so this
     * picks the native branch (Postgres) over the portable fallback (H2)
     * without any JDBC metadata spelunking. Evaluated lazily, cached, and
     * swallowed: a transient probe failure just means "use the portable
     * branch", which is always correct on H2 and safe on Postgres.
     */
    private val nativeClaimAvailable: Boolean by lazy {
        try {
            val row = jdbc.queryForMap(
                "SELECT COUNT(*) AS c FROM information_schema.routines " +
                    "WHERE routine_schema = 'tenant_common' " +
                    "AND routine_name = 'claim_stale_capture_jobs'",
                MapSqlParameterSource()
            )
            row["c"] != null && (row["c"] as Number).toLong() > 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Mark a job successfully processed; records the verified sha256 + retry
     * count. Clears [next_retry_at] so a completed job is never held back by
     * a stale delay (status = PROCESSED is terminal regardless).
     */
    fun markProcessed(eventId: String, verifiedSha256: String?, retries: Int = 0) {
        val tenant = requireTenant()
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs " +
                "SET status = 'PROCESSED', retries = :retries, verified_sha256 = :sha, finished_at = NOW(), " +
                "    next_retry_at = NULL " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenant))
                .addValue("eventId", eventId)
                .addValue("retries", retries)
                .addValue("sha", verifiedSha256)
        )
    }

    /**
     * Terminal FAILED (exhausted retries or a non-retryable cause). Clears
     * [next_retry_at]: a FAILED job is never re-queued.
     */
    fun markFailed(eventId: String, reason: String, retries: Int = 0) {
        val tenant = requireTenant()
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs " +
                "SET status = 'FAILED', retries = :retries, last_error = :reason, finished_at = NOW(), " +
                "    next_retry_at = NULL " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenant))
                .addValue("eventId", eventId)
                .addValue("retries", retries)
                .addValue("reason", reason)
        )
    }

    /**
     * Release a job back to the queue for a later attempt (transient storage /
     * OCR outage): PROCESSING → QUEUED, retries incremented, last error
     * recorded, started_at cleared so the next claim re-stamps it.
     *
     * V9 delayed retry: [nextRetryAt] is the earliest moment the job may be
     * claimed again (the backoff). A `null` [nextRetryAt] re-queues
     * immediately (crash recovery / drain re-drive of an already-elapsed
     * backoff); a non-null value pauses the retry so a transient storage
     * outage does not become a tight re-process loop. The caller computes it
     * from the retry count + the configured base / failure backoff.
     */
    fun requeueForRetry(eventId: String, retries: Int, reason: String, nextRetryAt: Instant? = null) {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("eventId", eventId)
            .addValue("retries", retries)
            .addValue("reason", reason)
            .addValue("nextRetryAt", nextRetryAt?.let(java.sql.Timestamp::from))
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs " +
                "SET status = 'QUEUED', retries = :retries, last_error = :reason, started_at = NULL, " +
                "    next_retry_at = :nextRetryAt " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            params
        )
    }

    // ── V9: attempt-history (one row per processing attempt) ────────────────

    /**
     * Append an attempt to the ordered history. A fresh accept logs
     * attempt 1 (the first real processing), each retry logs the next, and
     * the terminal outcome (PROCESSED / FAILED) logs the final one. This is
     * the audit trail the `retries` counter collapses; it never replaces the
     * counters, it preserves the per-attempt reason + timestamp.
     */
    fun recordAttempt(
        eventId: String,
        attemptNumber: Int,
        /** `RETRY` | `PROCESSED` | `FAILED` (the `chk_dpja_outcome` set). */
        outcome: String,
        reason: String? = null
    ) {
        val tenant = requireTenant()
        val job = byTenantAndEvent(tenant, eventId)
            ?: return // no job row → nothing to attach a history row to
        jdbc.update(
            "INSERT INTO tenant_common.document_processing_job_attempts " +
                "(id, tenant_id, firm_id, event_id, attempt_number, outcome, reason, occurred_at) " +
                "VALUES (:id, :tenantId, :firmId, :eventId, :attempt, :outcome, :reason, NOW())",
            MapSqlParameterSource()
                .addValue("id", java.util.UUID.randomUUID())
                .addValue("tenantId", UuidBinds.bind(tenant))
                .addValue("firmId", UuidBinds.bind(job.firmId))
                .addValue("eventId", eventId)
                .addValue("attempt", attemptNumber)
                .addValue("outcome", outcome)
                .addValue("reason", reason?.take(500))
        )
    }

    /** The ordered attempt history for a job (oldest first). */
    fun attemptsForEvent(eventId: String): List<ProcessingJobAttempt> {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("eventId", eventId)
        return jdbc.query(
            "SELECT event_id, attempt_number, outcome, reason, occurred_at " +
                "FROM tenant_common.document_processing_job_attempts " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId " +
                "ORDER BY attempt_number ASC, occurred_at ASC",
            params,
            attemptRowMapper
        )
    }

    /**
     * The next attempt number to record for a job: the count of attempts
     * already logged + 1 (a fresh job's first attempt is number 1).
     */
    fun nextAttemptNumber(eventId: String): Int {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("eventId", eventId)
        val row = jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_processing_job_attempts " +
                "WHERE tenant_id = :tenantId AND event_id = :eventId",
            params
        )
        return (row["n"] as Number).toInt() + 1
    }

    /**
     * Ownership + accessibility validation: read the captured document row
     * scoped to (bound tenant, [firmId]). Returns `null` when the document
     * does not exist OR belongs to a different firm/tenant (the scoped lookup
     * returns nothing → fail-closed, no cross-tenant read).
     */
    fun findDocument(documentId: String, firmId: String): CapturedDocument? {
        val tenant = requireTenant()
        val params = MapSqlParameterSource()
            .addValue("tenantId", UuidBinds.bind(tenant))
            .addValue("firmId", UuidBinds.bind(firmId))
            .addValue("documentId", UuidBinds.bind(documentId))
        val row = try {
            jdbc.queryForMap(
                "SELECT storage_key, tenant_id, firm_id, filename, mime_type FROM tenant_common.files " +
                    "WHERE id = :documentId AND tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL",
                params
            )
        } catch (_: org.springframework.dao.EmptyResultDataAccessException) {
            return null
        }
        return CapturedDocument(
            documentId = documentId,
            storageKey = row["storage_key"] as String,
            tenantId = row["tenant_id"].toString(),
            firmId = row["firm_id"].toString(),
            fileName = (row["filename"] as String?) ?: "",
            mimeType = row["mime_type"] as String?
        )
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "DocumentProcessingJobStore: no acting tenant bound — refusing to touch a tenant-scoped table"
        }
        return t
    }

    /** The (tenant, firm)-scoped document row we validated against. */
    data class CapturedDocument(
        val documentId: String,
        val storageKey: String,
        val tenantId: String,
        val firmId: String,
        /** The original on-disk name (drives the OCR file-type detection). */
        val fileName: String = "",
        /** The declared MIME (informational; OCR keys off the bytes first). */
        val mimeType: String? = null
    )
}

/** One row in `tenant_common.document_processing_job_attempts` (V9). */
data class ProcessingJobAttempt(
    val eventId: String,
    val attemptNumber: Int,
    val outcome: String,
    val reason: String?,
    val occurredAt: Instant?
)
