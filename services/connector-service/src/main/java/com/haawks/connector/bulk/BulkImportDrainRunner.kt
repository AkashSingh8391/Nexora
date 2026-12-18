package com.haawks.connector.bulk

import com.haawks.connector.config.ConnectorProperties
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.Duration

/**
 * The scheduled drain runner for the bulk-import queue (the D-017 half,
 * mirroring capture-service's [com.haawks.capture.CaptureJobDrainRunner]).
 *
 * A worker that dies mid-item (crash / restart / OOM) leaves QUEUED items
 * with a stale claim stamp, or RETRYABLE failed items under the attempt
 * cap — both sit in the queue until this tick re-drives them. The claim
 * is CROSS-tenant (V3's `claim_stale_bulk_items` on Postgres; the portable
 * fallback on the H2 test mirror), so the scheduler thread needs no
 * acting tenant of its own.
 *
 * Per claim, the runner binds [TenantContext] to the claim's tenant/firm
 * and runs the exact per-tenant capture path
 * ([com.haawks.connector.bulk.BulkImportWorker.runItem]), ALWAYS clearing
 * the context afterwards (the scheduler thread is reused across ticks).
 *
 * Gated by `haawks.connector.bulk.drain-enabled` (default OFF): the
 * request-driven resume is the primary path, this is the recovery path —
 * the same posture as capture-service's drain.
 */
@Service
class BulkImportDrainRunner(
    private val store: BulkImportStore,
    private val worker: BulkImportWorker,
    private val props: ConnectorProperties
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val bulk = props.bulk

    /** One drain tick. Scheduled with a fixed delay; a no-op unless
     *  `drain-enabled` is on. */
    @Scheduled(fixedDelayString = "\${haawks.connector.bulk.drain-poll-millis:15000}")
    fun drainTick() {
        if (!bulk.drainEnabled) return
        runOnce()
    }

    /**
     * Claim + process one batch. Returns the number of items re-driven
     * this tick. Exposed (and the no-gate variant of [drainTick]) so a
     * test or an ops re-drive endpoint can run exactly one tick without
     * the scheduler.
     */
    fun runOnce(): Int {
        if (!bulk.drainEnabled) {
            log.debug("bulk-drain: disabled — skipping tick")
            return 0
        }
        val claims: List<BulkImportStore.DrainedClaim> = try {
            store.drainClaimStale(
                maxItems = bulk.drainBatchSize,
                staleAfter = bulk.staleAfterMillis.millisToDuration(),
                maxItemRetries = bulk.maxItemRetries
            )
        } catch (e: Exception) {
            log.warn("bulk-drain: claim failed — backing off to the next tick ({})", e.message)
            return 0
        }
        if (claims.isEmpty()) return 0

        var reDriven = 0
        for (claim in claims) {
            TenantContext.set(claim.tenantId.toString(), claim.firmId.toString())
            try {
                log.info(
                    "bulk-drain: re-driving {} item(s) for run {} (tenant {}, firm {})",
                    claim.items.size, claim.runId, claim.tenantId, claim.firmId
                )
                reDriven += worker.runClaimedItems(claim)
            } catch (e: Exception) {
                // The item is already claimed (its stamp + attempts
                // bumped by the claim) — leave it; the next tick's
                // stale-claim rule recovers it. Never throw out of the
                // scheduler (a thrown tick stops the fixed-delay chain).
                log.error(
                    "bulk-drain: unexpected error re-driving run {} — {}",
                    claim.runId, e.message, e
                )
            } finally {
                TenantContext.clear()
            }
        }
        log.info("bulk-drain: re-driven {} item(s) this tick", reDriven)
        return reDriven
    }

    private fun Long.millisToDuration(): Duration = Duration.ofMillis(this)
}
