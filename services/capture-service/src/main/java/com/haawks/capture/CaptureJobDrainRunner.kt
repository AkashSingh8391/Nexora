package com.haawks.capture

import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.store.ProcessingJob
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * D-017: the wired scheduled drain runner.
 *
 * Before this class the drain tunables (`CAPTURE_DRAIN_ENABLED` /
 * `drain-poll-millis`) existed in `application.yml` but NOTHING executed on
 * them — a relaunch with `CAPTURE_DRAIN_ENABLED=true` produced zero drain
 * ticks, so QUEUED jobs a crashed/mis-booted worker left behind (and
 * re-queued retryable failures) sat in the queue indefinitely (observed
 * live in the 2026-12-08 UI audit: audit tenant jobs stuck QUEUED 3+ min
 * after relaunch).
 *
 * [runOnce] is the tick:
 *  1. Cross-tenant claim via `ProcessingJobStore.drainClaimStaleJobs` —
 *     the SECURITY DEFINER `tenant_common.claim_stale_capture_jobs`
 *     function (V7) on Postgres, a portable equivalent on H2. No
 *     [TenantContext] is required: the scheduler thread owns no tenant, and
 *     under RLS-FORCE a plain tenant-scoped scan fails closed to zero rows.
 *  2. For each claimed row: bind [TenantContext] to the row's tenant/firm,
 *     run the EXACT per-tenant processing path
 *     ([DocumentCaptureProcessingService.processJob] — the entry point its
 *     KDoc names for "a scheduled drain"), and ALWAYS clear the context
 *     afterwards (the scheduler thread is reused across ticks).
 *
 * The claim crosses tenants; all processing stays strictly tenant-scoped
 * (store WHERE-clauses + RLS both apply per row).
 *
 * V9 delayed-retry path: [retryTick] (default ON, on a short poll) claims
 * re-queued jobs whose backoff delay has elapsed
 * ([ProcessingJobStore.claimBackoffEligibleJobs]) and re-drives them on the
 * same per-tenant path. This is what actually SCHEDULES the delayed retry —
 * a re-queue only writes the eligibility timestamp; this tick turns it into
 * a re-process at the right moment.
 */
@Service
class CaptureJobDrainRunner(
    private val store: ProcessingJobStore,
    private val processingService: DocumentCaptureProcessingService,
    private val props: DocumentProcessingProperties
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * One drain tick. Scheduled with a fixed delay driven by the
     * `drain-poll-millis` property; a no-op unless `drain-enabled` is on.
     */
    @Scheduled(fixedDelayString = "\${haawks.capture.drain-poll-millis:15000}")
    fun drainTick() {
        if (!props.drainEnabled) return
        runOnce()
    }

    /**
     * V9 delayed-retry tick (default ON): claim the re-queued jobs whose
     * backoff delay has elapsed and re-drive them on the per-tenant path.
     * A no-op unless [DocumentProcessingProperties.retryTickEnabled] is on.
     */
    @Scheduled(fixedDelayString = "\${haawks.capture.retry-tick-poll-millis:5000}")
    fun retryTick() {
        if (!props.retryTickEnabled) return
        retryRunOnce()
    }

    /**
     * Claim + process one batch. Returns the number of rows re-driven this
     * tick. Exposed (and the no-gate variant of [drainTick]) so a test or an
     * ops re-drive endpoint can run exactly one tick without the scheduler.
     */
    fun runOnce(): Int {
        if (!props.drainEnabled) {
            log.debug("drain: disabled — skipping tick")
            return 0
        }
        val claimed: List<ProcessingJob> = try {
            store.drainClaimStaleJobs(props.drainBatchSize, props.drainStaleAfterMillis)
        } catch (e: Exception) {
            // DB unreachable etc. — back off until the next tick; NEVER
            // throw out of the scheduler (a thrown tick would stop the
            // fixed-delay chain for this method).
            log.warn(
                "drain: claim failed — backing off to the next tick ({})",
                e.message
            )
            return 0
        }
        if (claimed.isEmpty()) return 0
        processClaimed(claimed, "drain")
        return claimed.size
    }

    /**
     * One backoff-eligibility tick: claim + process the re-queued jobs whose
     * `next_retry_at` has elapsed. Exposed (and the no-gate variant of
     * [retryTick]) so a test can run exactly one tick without the scheduler.
     */
    fun retryRunOnce(): Int {
        val claimed: List<ProcessingJob> = try {
            store.claimBackoffEligibleJobs(props.drainBatchSize)
        } catch (e: Exception) {
            log.warn("retry-tick: claim failed — next tick ({})", e.message)
            return 0
        }
        if (claimed.isEmpty()) return 0
        processClaimed(claimed, "retry-tick")
        return claimed.size
    }

    /**
     * The shared claim→process loop: bind the claimed row's tenant/firm, run
     * the per-tenant path, always clear the context afterwards (the
     * scheduler thread must never carry a stale tenant into the next tick).
     */
    private fun processClaimed(claimed: List<ProcessingJob>, label: String) {
        for (job in claimed) {
            TenantContext.set(job.tenantId, job.firmId)
            try {
                log.info(
                    "{}: re-driving {} (tenant {}, firm {}, retry {}/{})",
                    label, job.eventId, job.tenantId, job.firmId,
                    job.retries, props.maxRetries
                )
                processingService.processJob(job)
            } catch (e: Exception) {
                // processJob classifies its own failures internally; this
                // catches only unexpected programming errors. The job is
                // already PROCESSING (the claim flipped it) — leave it; the
                // next tick's stale-claim rule recovers it.
                log.error("{}: unexpected error re-driving {} — {}", label, job.eventId, e.message, e)
            } finally {
                TenantContext.clear()
            }
        }
        log.info("{}: re-driven {} job(s) this tick", label, claimed.size)
    }
}
