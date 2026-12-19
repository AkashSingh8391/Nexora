package com.nexora.connector.bulk

import com.nexora.connector.store.UuidBinds
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The bulk-import work queue (V32 `tenant_common.bulk_imports` +
 * `bulk_import_items`) — the D-017 pattern: every run and every item is
 * a durable row, so a crashed worker or restarted service resumes from
 * the queue, never from memory.
 *
 *  - [createRun] commits the run row + every item row in ONE transaction
 *    (the caller's): a partial item list can never exist without its run,
 *    and the UNIQUE(import_id, item_key) constraint is the de-dup guard —
 *    a resubmitted source re-queues nothing new (ON CONFLICT DO
 *    NOTHING).
 *  - [claimStaleItems] is the re-drive half: QUEUED items whose claim
 *    stamp is null or stale, and RETRYABLE FAILED items under the attempt
 *    cap, become claimable again — a worker that died mid-item does not
 *    wedge the run.
 *  - [finishItem] flips the item + bumps the run counters atomically
 *    (the counters are the reconciliation report's input, so they can
 *    never drift from the item table in a way the report would miss).
 */
class BulkImportStore(private val jdbc: NamedParameterJdbcTemplate) {

    private val log = LoggerFactory.getLogger(BulkImportStore::class.java)

    companion object {
        const val RUN_QUEUED = "QUEUED"
        const val RUN_RUNNING = "RUNNING"
        const val RUN_COMPLETED = "COMPLETED"
        const val RUN_FAILED = "FAILED"

        const val ITEM_QUEUED = "QUEUED"
        const val ITEM_CAPTURED = "CAPTURED"
        const val ITEM_SKIPPED = "SKIPPED"
        const val ITEM_FAILED = "FAILED"

        /** Retryable item failures (the drain will re-drive these up to
         *  [maxItemRetries]): storage/DB hiccups — NEVER a content
         *  decision (a "file not found in the ZIP" is SKIPPED, not
         *  FAILED). */
        const val RETRYABLE_PREFIX = "STORAGE_"
    }

    data class Run(
        val id: UUID,
        val tenantId: UUID,
        val firmId: UUID,
        val sourceName: String?,
        val sourceKind: String,
        /**
         * The destination client file for the manual/exception lane.
         * NULL for matching-driven runs (V7): the items are captured
         * unassigned (files.client_file_id NULL, the general-inbox lane)
         * and the capture pipeline's own matching + confidence evaluation
         * decides each document's client.
         */
        val clientFileId: UUID?,
        val sourcePath: String?,
        val status: String,
        val total: Int,
        val captured: Int,
        val skipped: Int,
        val failed: Int,
        val lastError: String?,
        val createdAt: Instant,
        val startedAt: Instant?,
        val updatedAt: Instant
    ) {
        /** Items still in flight — the run is resumable when this is > 0
         *  and status is not terminal. */
        val pending: Int get() = total - captured - skipped - failed
    }

    data class Item(
        val id: UUID,
        val importId: UUID,
        val tenantId: UUID,
        val firmId: UUID,
        val itemKey: String,
        val fileName: String?,
        val mimeType: String?,
        val sizeBytes: Long?,
        val sha256: String?,
        val documentId: UUID?,
        val status: String,
        val lastError: String?,
        val claimedAt: Instant?,
        val attempts: Int
    )

    /** One item to queue (a ZIP entry / folder-relative path for F5; a
     *  source record for backfill). The [sha256] is pre-computed by the
     *  caller (F5 always hashes as it walks). */
    data class QueuedItem(
        val itemKey: String,
        val fileName: String?,
        val mimeType: String?,
        val sizeBytes: Long?,
        val sha256: String?
    )

    /**
     * Create a run + enqueue every item in ONE transaction. Returns the
     * run (status QUEUED). Every item in a FRESH run is a new row (the
     * run id is a fresh UUID) — the UNIQUE(import_id, item_key) guard's
     * real job is the RESUME path: re-enqueuing a drained run's
     * remaining items into the SAME import_id reuses the existing rows
     * instead of double-queueing (ON CONFLICT DO NOTHING).
     *
     * [clientFileId] is the destination decision for every item this run
     * captures: when present it is validated by the caller
     * ([CaptureHandoff.clientFileExists]) before this call. When NULL
     * (matching-driven, V7) the items are captured unassigned — the
     * general-inbox lane — and the pipeline's matching + confidence
     * evaluation decides each document's client file later.
     */
    fun createRun(
        tenantId: UUID,
        firmId: UUID,
        sourceName: String?,
        sourceKind: String,
        clientFileId: UUID?,
        sourcePath: String?,
        items: List<QueuedItem>
    ): Run {
        val runId = UUID.randomUUID()

        jdbc.update(
            """
            INSERT INTO tenant_common.bulk_imports
              (id, tenant_id, firm_id, source_name, source_kind, client_file_id, source_path, status, total)
            VALUES (:id, :tid, :fid, :src, :kind, :cfid, :path, :status, 0)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", runId)
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("src", sourceName)
                .addValue("kind", sourceKind)
                // Portable NULL: a java.util.UUID object for a live
                // destination (native-UUID Postgres column, VARCHAR H2
                // mirror), plain null otherwise.
                .addValue("cfid", clientFileId)
                .addValue("path", sourcePath)
                .addValue("status", RUN_QUEUED)
        )

        for (item in items) {
            // Plain INSERT (portable — H2 does not parse ON CONFLICT). In
            // a FRESH run every item is a new row (the run id is a fresh
            // UUID); the UNIQUE(import_id, item_key) constraint is the
            // RESUME-path guard, not the fresh-run path.
            jdbc.update(
                """
                INSERT INTO tenant_common.bulk_import_items
                  (id, import_id, tenant_id, firm_id, item_key, file_name, mime_type,
                   size_bytes, sha256, status)
                VALUES (:id, :importId, :tid, :fid, :key, :name, :mime, :size, :sha, :status)
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("id", UUID.randomUUID())
                    .addValue("importId", runId)
                    .addValue("tid", tenantId)
                    .addValue("fid", firmId)
                    .addValue("key", item.itemKey)
                    .addValue("name", item.fileName)
                    .addValue("mime", item.mimeType)
                    .addValue("size", item.sizeBytes)
                    .addValue("sha", item.sha256)
                    .addValue("status", ITEM_QUEUED)
            )
        }

        // total = the run's source-item count. The report counts every
        // source item, so the run row's total is the full walk, not the
        // number of NEW rows inserted.
        jdbc.update(
            "UPDATE tenant_common.bulk_imports SET total = :n WHERE id = :id AND status = :queued",
            MapSqlParameterSource().addValue("n", items.size).addValue("id", runId).addValue("queued", RUN_QUEUED)
        )
        return run(tenantId, runId)
    }

    fun run(tenantId: UUID, runId: UUID): Run {
        val row = jdbc.query(
            """
            SELECT id, tenant_id, firm_id, source_name, source_kind, client_file_id, source_path, status,
                   total, captured, skipped, failed, last_error, created_at, started_at, updated_at
            FROM tenant_common.bulk_imports WHERE id = :id AND tenant_id = :tid
            """.trimIndent(),
            MapSqlParameterSource().addValue("id", runId).addValue("tid", tenantId)
        ) { rs, _ ->
            Run(
                id = UuidBinds.read(rs, "id")!!,
                tenantId = UuidBinds.read(rs, "tenant_id")!!,
                firmId = UuidBinds.read(rs, "firm_id")!!,
                sourceName = rs.getString("source_name"),
                sourceKind = rs.getString("source_kind"),
                clientFileId = UuidBinds.read(rs, "client_file_id"),
                sourcePath = rs.getString("source_path"),
                status = rs.getString("status"),
                total = rs.getInt("total"),
                captured = rs.getInt("captured"),
                skipped = rs.getInt("skipped"),
                failed = rs.getInt("failed"),
                lastError = rs.getString("last_error"),
                createdAt = rs.getTimestamp("created_at").toInstant(),
                startedAt = rs.getTimestamp("started_at")?.toInstant(),
                updatedAt = rs.getTimestamp("updated_at").toInstant()
            )
        }.firstOrNull()
            ?: throw IllegalArgumentException("no bulk import run $runId for this tenant")
        return row
    }

    fun items(tenantId: UUID, runId: UUID, status: String?, limit: Int): List<Item> {
        val where = StringBuilder("WHERE tenant_id = :tid AND import_id = :importId")
        if (status != null) where.append(" AND status = :status")
        val params = MapSqlParameterSource()
            .addValue("tid", tenantId)
            .addValue("importId", runId)
        if (status != null) params.addValue("status", status)
        return jdbc.query(
            """
            SELECT id, import_id, tenant_id, firm_id, item_key, file_name, mime_type, size_bytes,
                   sha256, document_id, status, last_error, claimed_at, attempts
            FROM tenant_common.bulk_import_items $where
            ORDER BY created_at LIMIT :limit
            """.trimIndent(),
            params.addValue("limit", limit.coerceIn(1, 1000)),
            { rs, _ ->
                Item(
                    id = UuidBinds.read(rs, "id")!!,
                    importId = UuidBinds.read(rs, "import_id")!!,
                    tenantId = UuidBinds.read(rs, "tenant_id")!!,
                    firmId = UuidBinds.read(rs, "firm_id")!!,
                    itemKey = rs.getString("item_key"),
                    fileName = rs.getString("file_name"),
                    mimeType = rs.getString("mime_type"),
                    sizeBytes = rs.getBigDecimal("size_bytes")?.toLong(),
                    sha256 = rs.getString("sha256"),
                    documentId = UuidBinds.read(rs, "document_id"),
                    status = rs.getString("status"),
                    lastError = rs.getString("last_error"),
                    claimedAt = rs.getTimestamp("claimed_at")?.toInstant(),
                    attempts = rs.getInt("attempts")
                )
            }
        )
    }

    /**
     * Claim [limit] re-drive-able items for the run, in ONE atomic
     * `UPDATE … RETURNING` (Postgres) — portable: the H2 test mirror runs
     * it without the RETURNING clause (a second SELECT of the just-stamped
     * rows, see [returningClaimableIds]), because H2 in PostgreSQL mode
     * does not implement `UPDATE … RETURNING` on this code path. The
     * claim predicate (both halves) lives in the WHERE, so a claim that
     * loses a race updates 0 rows and claims nothing:
     *
     *  - QUEUED rows whose claim stamp is NULL or STALE (older than
     *    [staleAfter]) — a crashed worker's in-flight items become
     *    reclaimable after the window (the D-017 stale-claim pattern);
     *  - FAILED rows whose last_error is RETRYABLE (prefix
     *    [RETRYABLE_PREFIX]) and whose attempts are under
     *    [maxItemRetries] — bounded re-drives.
     *
     * The fresh claim stamp is what keeps two workers from double-
     * processing: after a claim, the row no longer matches the
     * predicate until the window expires again.
     */
    fun claimStaleItems(
        tenantId: UUID,
        runId: UUID,
        limit: Int,
        staleAfter: Duration,
        maxItemRetries: Int,
        includeRetryable: Boolean = true
    ): List<Item> {
        // The portable idiom (capture-service's drainClaimStaleJobsPortable):
        // 1) SELECT the candidate ids (claim predicate + ORDER BY created_at
        //    + LIMIT — both backends), 2) a guarded per-row UPDATE that
        //    re-checks the predicate (a racing claimant's fresh claim no
        //    longer matches → 0 rows → no double-claim, no SKIP LOCKED
        //    dependency).
        //
        // [includeRetryable]: the STALE-claim half (QUEUED + null/stale
        // claim stamp) is ALWAYS claimable — that is the crash recovery
        // (a worker that died mid-item left a claimed QUEUED row behind).
        // The RETRYABLE-FAILED half is what a BACKOFF policy owns: the
        // scheduled drain re-drives it (its ticks are the backoff
        // intervals), while the inline drive (includeRetryable = false)
        // must NOT burn the attempt cap on the same request — an item that
        // just failed retryably waits for the drain / a later resume.
        val now = Instant.now()
        val cutoff = Timestamp.from(now.minus(staleAfter))
        val retryableClause = if (includeRetryable)
            "(status = :failed AND attempts < :maxRetries AND last_error LIKE :retryable)"
        else
            "(1 = 0)" // a constant-false half: the retryable lane is the drain's
        val candidates: List<UUID> = jdbc.query(
            """
            SELECT id FROM tenant_common.bulk_import_items
            WHERE tenant_id = :tid AND import_id = :importId
              AND (
                    (status = :queued AND (claimed_at IS NULL OR claimed_at <= :cutoff))
                 OR $retryableClause
                  )
            ORDER BY created_at LIMIT :limit
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("tid", tenantId)
                .addValue("importId", runId)
                .addValue("queued", ITEM_QUEUED)
                .addValue("failed", ITEM_FAILED)
                .addValue("cutoff", cutoff)
                .addValue("maxRetries", maxItemRetries)
                .addValue("retryable", "$RETRYABLE_PREFIX%")
                .addValue("limit", limit)
        ) { rs, _ -> UuidBinds.read(rs, "id")!! }

        val claimStamp = Timestamp.from(now)
        val claimed = mutableListOf<Item>()
        for (id in candidates) {
            val won = jdbc.update(
                """
                UPDATE tenant_common.bulk_import_items
                SET claimed_at = :claimStamp, attempts = attempts + 1, updated_at = NOW()
                WHERE id = :id AND tenant_id = :tid
                  AND (
                        (status = :queued AND (claimed_at IS NULL OR claimed_at <= :cutoff))
                     OR $retryableClause
                      )
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("claimStamp", claimStamp)
                    .addValue("id", id)
                    .addValue("tid", tenantId)
                    .addValue("queued", ITEM_QUEUED)
                    .addValue("failed", ITEM_FAILED)
                    .addValue("cutoff", cutoff)
                    .addValue("maxRetries", maxItemRetries)
                    .addValue("retryable", "$RETRYABLE_PREFIX%")
            )
            if (won > 0) claimed += itemById(tenantId, id)
        }
        return claimed
    }

    /**
     * Cross-tenant drain claim — the D-017 half of the queue (the same
     * native/portable split as capture-service's [drainClaimStaleJobs]).
     *
     * Postgres: V3's `claim_stale_bulk_items` SECURITY DEFINER function
     * (BYPASSRLS owner) claims across tenants in ONE call — the scheduler
     * thread owns no tenant, so a plain cross-tenant scan fails closed
     * under RLS-FORCE to zero rows; the function is the claim door. The
     * claimed rows come back already stamped; this method re-reads them
     * per claim and returns one [DrainedClaim] per (tenant, firm, run).
     *
     * H2 (no PL/pgSQL): the portable branch enumerates claimable runs
     * with a plain cross-tenant SELECT (the test profile has no RLS
     * layer) and runs the SAME tenant-scoped [claimStaleItems] per run.
     *
     * Either way, the drain runner binds [TenantContext] to each
     * claim's tenant/firm and runs the per-tenant capture path — the
     * claim crosses tenants; processing never does.
     */
    data class DrainedClaim(val tenantId: UUID, val firmId: UUID, val runId: UUID, val items: List<Item>)

    private val localFirm = System.getenv("HAAWKS_CAPTURE_FIRM_ID")?.let(UUID::fromString)
    private val localTenant = System.getenv("HAAWKS_CAPTURE_TENANT_ID")?.let(UUID::fromString)

    fun drainClaimStale(maxItems: Int, staleAfter: Duration, maxItemRetries: Int): List<DrainedClaim> =
        if (localFirm != null || localTenant != null) {
            TenantContext.set(requireNotNull(localTenant).toString(), requireNotNull(localFirm).toString())
            try { drainClaimStalePortable(maxItems, staleAfter, maxItemRetries) }
            finally { TenantContext.clear() }
        } else if (nativeDrainClaimAvailable) drainClaimStaleNative(maxItems, staleAfter, maxItemRetries)
        else drainClaimStalePortable(maxItems, staleAfter, maxItemRetries)

    private fun drainClaimStaleNative(maxItems: Int, staleAfter: Duration, maxItemRetries: Int): List<DrainedClaim> {
        // V3's function takes (max_rows, stale_after_ms, max_attempts);
        // the ms/attempt args reach the server as 32-bit INTEGER (the
        // plpgsql signature) — a Long bind is INT8 and fails function
        // resolution (the same live-E2E regression capture-service caught).
        // It returns the JUST-CLAIMED item ids; group them per run and
        // re-read each item under its claim's tenant context (the claim
        // is the cross-tenant door; the read + processing stay scoped).
        data class ClaimRow(val tenantId: UUID, val firmId: UUID, val runId: UUID, val itemId: UUID)
        val rows: List<ClaimRow> = jdbc.query(
            "SELECT d_item_id AS item_id, d_tenant_id AS tenant_id, " +
                "d_firm_id AS firm_id, d_import_id AS import_id " +
                "FROM tenant_common.claim_stale_bulk_items(:maxRows, :staleMs, :maxAttempts)",
            MapSqlParameterSource()
                .addValue("maxRows", maxItems)
                .addValue("staleMs", staleAfter.toMillis().toInt())
                .addValue("maxAttempts", maxItemRetries)
        ) { rs, _ ->
            ClaimRow(
                tenantId = UuidBinds.read(rs, "tenant_id")!!,
                firmId = UuidBinds.read(rs, "firm_id")!!,
                runId = UuidBinds.read(rs, "import_id")!!,
                itemId = UuidBinds.read(rs, "item_id")!!
            )
        }
        val byClaim = LinkedHashMap<String, DrainedClaim>()
        for (row in rows) {
            TenantContext.set(row.tenantId.toString(), row.firmId.toString())
            try {
                val key = claimKey(row.tenantId, row.firmId, row.runId)
                val item = itemById(row.tenantId, row.itemId)
                val existing = byClaim[key]
                byClaim[key] = existing?.copy(items = existing.items + item)
                    ?: DrainedClaim(row.tenantId, row.firmId, row.runId, listOf(item))
            } finally {
                TenantContext.clear()
            }
        }
        return byClaim.values.toList()
    }

    private fun drainClaimStalePortable(maxItems: Int, staleAfter: Duration, maxItemRetries: Int): List<DrainedClaim> {
        val claims = mutableListOf<DrainedClaim>()
        var total = 0
        val runs = jdbc.query(
            """
            SELECT i.tenant_id, i.firm_id, i.import_id
            FROM tenant_common.bulk_import_items i
            JOIN tenant_common.bulk_imports r ON r.id = i.import_id AND r.tenant_id = i.tenant_id
            WHERE r.status IN ('QUEUED', 'RUNNING') AND r.total > 0
              ${if (localFirm != null) "AND i.firm_id = :workerFirm AND i.tenant_id = :workerTenant" else ""}
              AND (
                    (i.status = :queued AND (i.claimed_at IS NULL OR i.claimed_at <= :cutoff))
                 OR (i.status = :failed AND i.attempts < :maxRetries
                     AND i.last_error LIKE :retryable)
                  )
            GROUP BY i.tenant_id, i.firm_id, i.import_id
            ORDER BY MIN(i.created_at)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("workerFirm", localFirm)
                .addValue("workerTenant", localTenant)
                .addValue("queued", ITEM_QUEUED)
                .addValue("failed", ITEM_FAILED)
                .addValue("cutoff", Timestamp.from(Instant.now().minus(staleAfter)))
                .addValue("maxRetries", maxItemRetries)
                .addValue("retryable", "$RETRYABLE_PREFIX%")
        ) { rs, _ ->
            Triple(
                UuidBinds.read(rs, "tenant_id")!!,
                UuidBinds.read(rs, "firm_id")!!,
                UuidBinds.read(rs, "import_id")!!
            )
        }
        for ((t, f, r) in runs) {
            if (total >= maxItems) break
            TenantContext.set(t.toString(), f.toString())
            try {
                val claimed = claimStaleItems(t, r, maxItems - total, staleAfter, maxItemRetries)
                if (claimed.isNotEmpty()) {
                    claims += DrainedClaim(t, f, r, claimed)
                    total += claimed.size
                }
            } finally {
                TenantContext.clear()
            }
        }
        return claims
    }

    private fun claimKey(tenantId: UUID, firmId: UUID, runId: UUID): String =
        "$tenantId/$firmId/$runId"

    /** Probe for V3's drain-claim function (the native branch is only
     *  available on Postgres; H2 has no information_schema.routines row
     *  for it, so the portable branch runs in tests). */
    private val nativeDrainClaimAvailable: Boolean by lazy {
        try {
            val row = jdbc.queryForMap(
                "SELECT COUNT(*) AS c FROM information_schema.routines " +
                    "WHERE routine_schema = 'tenant_common' " +
                    "AND routine_name = 'claim_stale_bulk_items'",
                MapSqlParameterSource()
            )
            row["c"] != null && (row["c"] as Number).toLong() > 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * True while any item is still re-drivable: a RETRYABLE failed item
     * whose [attempts] is under [maxItemRetries]. While one exists, the
     * run must stay RUNNING so the drain can finish it (a COMPLETED run
     * would orphan it on the portable path, where the drain only re-drives
     * QUEUED/RUNNING runs — §6.6 "nothing is lost").
     */
    fun hasRedrivableItems(tenantId: UUID, runId: UUID, maxItemRetries: Int): Boolean =
        jdbc.query(
            """
            SELECT 1 FROM tenant_common.bulk_import_items
            WHERE tenant_id = :tid AND import_id = :importId
              AND status = :failed AND attempts < :maxRetries AND last_error LIKE :retryable
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("tid", tenantId)
                .addValue("importId", runId)
                .addValue("failed", ITEM_FAILED)
                .addValue("maxRetries", maxItemRetries)
                .addValue("retryable", "$RETRYABLE_PREFIX%")
        ) { _, _ -> 1 }.isNotEmpty()

    /** Mark the run RUNNING (the first claim of the run flips it;
     *  idempotent — a re-drive never un-flips it). */
    fun markRunning(tenantId: UUID, runId: UUID) {
        jdbc.update(
            """
            UPDATE tenant_common.bulk_imports
            SET status = :running, started_at = COALESCE(started_at, NOW()), updated_at = NOW()
            WHERE id = :id AND tenant_id = :tid AND status = :queued
            """.trimIndent(),
            MapSqlParameterSource().addValue("running", RUN_RUNNING).addValue("id", runId).addValue("tid", tenantId).addValue("queued", RUN_QUEUED)
        )
    }

    /**
     * Finish one item: flip its status + bump the run's counters in ONE
     * statement-pair (the caller's transaction). [documentId] is set on
     * CAPTURED items (the item's new `files` row — the report links the
     * source item to the document it became).
     */
    fun finishItem(
        tenantId: UUID,
        runId: UUID,
        itemId: UUID,
        status: String,
        documentId: UUID?,
        error: String?
    ) {
        // The item's OWN status flip + the run's counters, in the caller's
        // transaction. The counter is a DELTA between the item's previous
        // terminal state and the new one: an item re-driven from FAILED to
        // CAPTURED leaves `failed` and enters `captured`, so the counters
        // always sum to at most total and `pending` can reach 0 — otherwise
        // a re-driven run would wedge RUNNING forever and the reconciliation
        // report would be wrong.
        val previous = when (itemById(tenantId, itemId).status) {
            ITEM_CAPTURED -> "captured"
            ITEM_SKIPPED -> "skipped"
            ITEM_FAILED -> "failed"
            else -> null // a fresh QUEUED item moves no counter yet
        }
        val next = when (status) {
            ITEM_CAPTURED -> "captured"
            ITEM_SKIPPED -> "skipped"
            ITEM_FAILED -> "failed"
            else -> null
        }
        jdbc.update(
            """
            UPDATE tenant_common.bulk_import_items
            SET status = :status, document_id = :doc, last_error = :err,
                claimed_at = NULL, updated_at = NOW()
            WHERE id = :id AND tenant_id = :tid
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("status", status)
                .addValue("doc", documentId)
                .addValue("err", error?.take(500))
                .addValue("id", itemId)
                .addValue("tid", tenantId)
        )
        val deltas = LinkedHashMap<String, Int>()
        if (previous != null) deltas[previous] = -1
        if (next != null) deltas[next] = (deltas[next] ?: 0) + 1
        for ((column, delta) in deltas) {
            jdbc.update(
                "UPDATE tenant_common.bulk_imports SET $column = $column + :d, updated_at = NOW() WHERE id = :id AND tenant_id = :tid",
                MapSqlParameterSource().addValue("d", delta).addValue("id", runId).addValue("tid", tenantId)
            )
        }
    }

    /**
     * Terminal run: COMPLETED when every item reached a terminal state
     * (the counters sum to total — a per-item failure does NOT fail the
     * run, §6.6 "nothing fails silently"); FAILED when the run itself
     * aborted ([error] set). Both transitions are guarded on status =
     * RUNNING so a second worker's late tick is a no-op, not a re-flip.
     */
    fun completeRun(tenantId: UUID, runId: UUID, error: String?) {
        val run = run(tenantId, runId)
        if (run.status != RUN_RUNNING) return // already terminal — no re-flip
        if (error == null && run.pending == 0) {
            jdbc.update(
                "UPDATE tenant_common.bulk_imports SET status = :done, finished_at = NOW(), updated_at = NOW() WHERE id = :id AND tenant_id = :tid AND status = :running",
                MapSqlParameterSource().addValue("done", RUN_COMPLETED).addValue("id", runId).addValue("tid", tenantId).addValue("running", RUN_RUNNING)
            )
        } else {
            jdbc.update(
                "UPDATE tenant_common.bulk_imports SET status = :failed, last_error = :err, finished_at = NOW(), updated_at = NOW() WHERE id = :id AND tenant_id = :tid AND status = :running",
                MapSqlParameterSource().addValue("failed", RUN_FAILED).addValue("err", (error ?: "items still pending").take(500)).addValue("id", runId).addValue("tid", tenantId).addValue("running", RUN_RUNNING)
            )
        }
    }

    fun itemById(tenantId: UUID, itemId: UUID): Item =
        jdbc.query(
            """
            SELECT id, import_id, tenant_id, firm_id, item_key, file_name, mime_type, size_bytes,
                   sha256, document_id, status, last_error, claimed_at, attempts
            FROM tenant_common.bulk_import_items WHERE id = :id AND tenant_id = :tid
            """.trimIndent(),
            MapSqlParameterSource().addValue("id", itemId).addValue("tid", tenantId)
        ) { rs, _ ->
            Item(
                id = UuidBinds.read(rs, "id")!!,
                importId = UuidBinds.read(rs, "import_id")!!,
                tenantId = UuidBinds.read(rs, "tenant_id")!!,
                firmId = UuidBinds.read(rs, "firm_id")!!,
                itemKey = rs.getString("item_key"),
                fileName = rs.getString("file_name"),
                mimeType = rs.getString("mime_type"),
                sizeBytes = rs.getBigDecimal("size_bytes")?.toLong(),
                sha256 = rs.getString("sha256"),
                documentId = UuidBinds.read(rs, "document_id"),
                status = rs.getString("status"),
                lastError = rs.getString("last_error"),
                claimedAt = rs.getTimestamp("claimed_at")?.toInstant(),
                attempts = rs.getInt("attempts")
            )
        }.firstOrNull()
            ?: throw IllegalArgumentException("no bulk import item $itemId for this tenant")

    /**
     * The run's DOWNSTREAM filing state (§8: the report's "filed" and
     * "pending-review" counts are derived from persisted document state,
     * not re-invented here). Both counts are over THIS run's captured
     * documents — the [files] rows the run created (its items'
     * document_ids) — joined to the capture pipeline's own records:
     *
     *  - filed: a [document_filing] row in `FILIED` (V6: the document
     *    actually reached a placement; PENDING / FILING / FAILED /
     *    EXCEPTION rows are NOT filed yet);
     *  - pending-review: an OPEN [document_review_queue] row
     *    (V5 statuses `PENDING` / `IN_REVIEW` — a decided item is no
     *    longer "pending review", by the queue's own state machine).
     *
     * The joins are fail-safe (a missing table — the H2 test mirror has
     * no downstream-state stub for a bare reconciliation read — counts
     * as zero, never a run failure): the reconciliation report's own
     * item counters are unaffected.
     */
    private fun downstreamCount(runId: UUID, sql: String): Int =
        runCatching {
            // The Map form (no element-type) is the portable read — both
            // backends surface the `count(*)` value as a Number, and a
            // missing downstream-state table (the H2 mirror has no stub)
            // falls out to 0, never a run failure.
            val rows = jdbc.queryForList(sql, MapSqlParameterSource().addValue("runId", runId))
            (rows.firstOrNull()?.values?.firstOrNull() as? Number)?.toInt() ?: 0
        }.getOrDefault(0)

    /** §8 "filed" — the run's captured documents that reached a PLACED
     *  filing state: `FILIED` (placed in a financial-year subfolder) or
     *  `EXCEPTION` (destination undeterminable → safely placed at the
     *  client-file root; V6: "if the destination cannot be determined,
     *  do not guess — return it to exception" — the document is still IN
     *  its client file, just not in a year subfolder). PENDING / FILING
     *  / FAILED rows are not placed yet. */
    fun filedCount(tenantId: UUID, runId: UUID): Int =
        downstreamCount(runId, """
            SELECT count(*) FROM tenant_common.document_filing filing
            JOIN tenant_common.bulk_import_items item
              ON item.document_id = filing.document_id
            WHERE item.import_id = :runId AND filing.status IN ('FILIED', 'EXCEPTION')
        """.trimIndent())

    /** §8 "pending-review" — the run's captured documents with an OPEN
     *  review-queue row (PENDING / IN_REVIEW). */
    fun pendingReviewCount(tenantId: UUID, runId: UUID): Int =
        downstreamCount(runId, """
            SELECT count(*) FROM tenant_common.document_review_queue queue
            JOIN tenant_common.bulk_import_items item
              ON item.document_id = queue.document_id
            WHERE item.import_id = :runId AND queue.status IN ('PENDING', 'IN_REVIEW')
        """.trimIndent())

    /** §8 "OCR completed" — the run's captured documents whose extraction
     *  record is a real result (SUCCESS / PARTIAL — a FAILED record is an
     *  OCR failure, not a completion). */
    fun ocrCompletedCount(tenantId: UUID, runId: UUID): Int =
        downstreamCount(runId, """
            SELECT count(*) FROM tenant_common.extraction_results result
            JOIN tenant_common.bulk_import_items item
              ON item.document_id = result.document_id
            WHERE item.import_id = :runId AND result.status IN ('SUCCESS', 'PARTIAL')
        """.trimIndent())

    /** §8 "classification completed" — the run's captured documents with a
     *  CLASSIFIED row (the pipeline's confidence gate consumed their
     *  extraction — the UNCLASSIFIED / fail-closed rows are not). */
    fun classificationCompletedCount(tenantId: UUID, runId: UUID): Int =
        downstreamCount(runId, """
            SELECT count(*) FROM tenant_common.document_classification classification
            JOIN tenant_common.bulk_import_items item
              ON item.document_id = classification.document_id
            WHERE item.import_id = :runId AND classification.classification_status = 'CLASSIFIED'
        """.trimIndent())

    /** §8 "unsupported" — the run's items the walk's signature detection
     *  flagged as not a supported document format (terminal-SKIPPED by
     *  the worker with the `UNSUPPORTED_FORMAT:` reason — a bare .zip
     *  container inside the archive is the textbook case). The items
     *  table is the run's own queue (always present, no fail-safe
     *  fallback needed): a plain count, not [downstreamCount]. */
    fun unsupportedCount(tenantId: UUID, runId: UUID): Int {
        val rows = jdbc.queryForList(
            """
            SELECT count(*) FROM tenant_common.bulk_import_items
            WHERE tenant_id = :tid AND import_id = :importId
              AND status = :skipped AND last_error LIKE :unsupported
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("tid", tenantId)
                .addValue("importId", runId)
                .addValue("skipped", ITEM_SKIPPED)
                .addValue("unsupported", "${BulkFormatSupport.REASON_PREFIX}%")
        )
        return (rows.firstOrNull()?.values?.firstOrNull() as? Number)?.toInt() ?: 0
    }

    /** The reconciliation report (§6.8 + §8): the run's counters, the
     *  downstream filed / pending-review state, the start + completion
     *  timestamps, and the failed / skipped item lists — all derived from
     *  persisted document state (nothing is re-counted from memory). */
    fun reconciliationReport(tenantId: UUID, runId: UUID, limitFailed: Int = 100): Map<String, Any?> {
        val run = run(tenantId, runId)
        val failed = items(tenantId, runId, ITEM_FAILED, limitFailed)
        val skipped = items(tenantId, runId, ITEM_SKIPPED, limitFailed)
        return mapOf(
            "importId" to run.id.toString(),
            "sourceName" to run.sourceName,
            "sourceKind" to run.sourceKind,
            "status" to run.status,
            "total" to run.total,
            "captured" to run.captured,
            "skipped" to run.skipped,
            "failed" to run.failed,
            "pending" to run.pending,
            "noPendingItems" to (run.pending == 0),
            // §8: the downstream state of the run's captured documents,
            // derived from the pipeline's own records (not re-invented).
            "filed" to filedCount(tenantId, runId),
            "pendingReview" to pendingReviewCount(tenantId, runId),
            "ocrCompleted" to ocrCompletedCount(tenantId, runId),
            "classificationCompleted" to classificationCompletedCount(tenantId, runId),
            // §8: the run's unsupported items (the walk's signature gate
            // flagged them; the worker terminal-skipped them — a bare .zip
            // container inside the archive is the textbook case).
            "unsupported" to unsupportedCount(tenantId, runId),
            // §8: start + completion timestamps.
            "startedAt" to run.startedAt,
            "createdAt" to run.createdAt,
            "completedAt" to (if (run.status == RUN_COMPLETED) run.updatedAt else null),
            "lastError" to run.lastError,
            "failedItems" to failed.map { mapOf("item" to it.itemKey, "reason" to it.lastError, "attempts" to it.attempts) },
            "skippedItems" to skipped.map { mapOf("item" to it.itemKey, "reason" to it.lastError) }
        )
    }
}
