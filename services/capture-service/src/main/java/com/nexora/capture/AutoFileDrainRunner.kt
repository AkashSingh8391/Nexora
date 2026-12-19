package com.nexora.capture

import com.nexora.capture.confidence.ConfidenceEvaluation
import com.nexora.capture.config.DocumentProcessingProperties
import com.nexora.capture.event.DocumentClassifiedEvent
import com.nexora.capture.filing.FilingMethod
import com.nexora.capture.filing.FilingService
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentConfidenceStore
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * The high-confidence lane's recovery drain (V10 claim functions):
 *
 *  1. AUTO-FILE TICK ([autoFileDrainTick] — gated by
 *     [DocumentProcessingProperties.autoFileDrainEnabled], OFF by default:
 *     the placement itself is still the `auto-file-enabled` business
 *     approval, this only removes the "lost event" wedge): claims every
 *     AUTO-processed document with no FILIED record (cross-tenant, D-017
 *     posture, oldest first, retry-bounded) and places it through
 *     [FilingService.fileAutoProcessed] under the CLAIMED row's tenant
 *     context. A re-drive is a safe no-op where it should be: a FILIED
 *     record is excluded from the claim, a PENDING intent re-enters the
 *     same single-record lane, and an exhausted failure is left for a
 *     human.
 *
 *  2. LOST-EVENT TICK ([unscoredDrainTick] — gated by
 *     [DocumentProcessingProperties.unscoredDrainEnabled], ON by default
 *     like the retry tick): claims every LIVE classified document that
 *     never got a confidence row — the `DOCUMENT_CLASSIFIED` event (or the
 *     whole confidence stage) was lost. Each is re-driven through
 *     [ConfidenceEvaluationService.handle] with a synthetic pointer event
 *     built from the row's OWN stored statuses (the event carries pointers,
 *     not payloads — a real event is not required to recover). The
 *     confidence stage is idempotent: a replay refreshes the row, enqueues
 *     the human-actionable decisions, and (AUTO-FILE ON) the auto-file tick
 *     above places the AUTO-processed ones. Without this, an uncertain
 *     document whose event was lost never reaches the review queue — the
 *     live 2026-12-10 case (an UNMATCHED classification row with no
 *     confidence row and no queue item).
 *
 * Both ticks own NO tenant: the claims cross tenants (SECURITY DEFINER on
 * PostgreSQL, portable SQL on H2); all PLACEMENT / EVALUATION stays
 * strictly tenant-scoped, bound per claimed row and ALWAYS cleared
 * afterwards (the scheduler thread is reused across ticks — D-017).
 */
@Service
class AutoFileDrainRunner(
    private val confidenceStore: DocumentConfidenceStore,
    private val classificationStore: DocumentClassificationStore,
    private val filingService: FilingService,
    private val confidenceService: ConfidenceEvaluationService,
    private val props: DocumentProcessingProperties
) {
    private val log = LoggerFactory.getLogger(AutoFileDrainRunner::class.java)

    /** One auto-file tick: claim + place every unfiled AUTO-processed document.
     *  Exposed (and no-gate) so a test / ops re-drive can run exactly one
     *  tick. Returns the number of placements attempted this tick. */
    @Scheduled(fixedDelayString = "\${nexora.capture.auto-file-drain-poll-millis:30000}")
    fun autoFileDrainTick() {
        if (!props.autoFileDrainEnabled) return
        runAutoFileDrainOnce()
    }

    /** One lost-event tick: claim + re-score every unscored classified document.
     *  Exposed (and no-gate) so a test / ops re-drive can run exactly one
     *  tick. Returns the number of documents re-scored this tick. */
    @Scheduled(fixedDelayString = "\${nexora.capture.unscored-drain-poll-millis:30000}")
    fun unscoredDrainTick() {
        if (!props.unscoredDrainEnabled) return
        runUnscoredDrainOnce()
    }

    fun runAutoFileDrainOnce(): Int {
        if (!props.autoFileDrainEnabled) {
            log.debug("auto-file drain: disabled — skipping tick")
            return 0
        }
        val claimed = try {
            confidenceStore.claimUnfiledAutoProcessed(
                props.autoFileDrainBatchSize, props.autoFileDrainMaxAttempts
            )
        } catch (e: Exception) {
            log.warn("auto-file drain: claim failed — retrying next tick: {}", e.message, e)
            return 0
        }
        var placed = 0
        for (row in claimed) {
            TenantContext.set(row.tenantId, row.firmId)
            try {
                val outcome = filingService.fileAutoProcessed(
                    row.tenantId, row.firmId, row.documentId, FilingMethod.AUTO
                )
                placed++
                log.info(
                    "auto-file drain: document {} -> {} ({})",
                    row.documentId, outcome.status, outcome.reason
                )
            } catch (e: Exception) {
                // No false success: a placement failure is recorded on the
                // filing record (fileAutoProcessed lands it there before
                // throwing); the tick moves on, the next tick retries until
                // the bound, then leaves it for a human.
                log.warn(
                    "auto-file drain: document {} placement failed — recorded for retry: {}",
                    row.documentId, e.message, e
                )
            } finally {
                TenantContext.clear()
            }
        }
        return placed
    }

    fun runUnscoredDrainOnce(): Int {
        if (!props.unscoredDrainEnabled) {
            log.debug("unscored drain: disabled — skipping tick")
            return 0
        }
        val claimed = try {
            classificationStore.claimUnscoredClassified(props.unscoredDrainBatchSize)
        } catch (e: Exception) {
            log.warn("unscored drain: claim failed — retrying next tick: {}", e.message, e)
            return 0
        }
        var rescored = 0
        for (row in claimed) {
            TenantContext.set(row.tenantId, row.firmId)
            try {
                val event = DocumentClassifiedEvent(
                    eventId = "drain-" + row.ocrEventId?.takeIf { it.isNotBlank() } ?: row.documentId,
                    eventType = DocumentClassifiedEvent.EVENT_TYPE,
                    tenantId = row.tenantId,
                    firmId = row.firmId,
                    documentId = row.documentId,
                    version = 1,
                    classificationStatus = row.classificationStatus ?: "UNCLASSIFIED",
                    matchingStatus = row.matchingStatus ?: "UNMATCHED"
                )
                val evaluation = confidenceService.handle(event)
                rescored++
                log.info(
                    "unscored drain: document {} -> {} (lost-event recovery)",
                    row.documentId, evaluation.decision.name
                )
            } catch (e: Exception) {
                // A document that still cannot be scored stays claimed next
                // tick ONLY if it has no confidence row — a failure that
                // wrote nothing. Bounded by the LIVE files row in the claim.
                log.warn(
                    "unscored drain: document {} re-score failed — left for next tick: {}",
                    row.documentId, e.message, e
                )
            } finally {
                TenantContext.clear()
            }
        }
        return rescored
    }
}
