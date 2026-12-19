package com.nexora.capture

import com.nexora.capture.config.DocumentProcessingProperties
import com.nexora.capture.event.DocumentClassifiedEvent
import com.nexora.capture.event.OcrCompletedEvent
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * The stranded-capture recovery lane (V14) — the historical half of the
 * OCR-announce fix.
 *
 * The forward fix ([OcrCompletedPublisher.publishUnreadable], wired into the
 * `Skipped` / `Terminal` outcomes of [DocumentCaptureProcessingService.processJob])
 * stops NEW documents from stranding: a retrieved document whose OCR was
 * disabled or terminally failed now publishes a text-less `OCR_COMPLETED`
 * event, so the downstream classification → confidence → Staff Review Queue
 * chain still runs and the document reaches a human instead of sitting
 * silently in the General Inbox.
 *
 * But the ~100 documents captured BEFORE that fix have no classification row
 * at all (a PROCESSED job with no extraction result, or a terminal-FAILED OCR
 * job) — no drain ever recovered a *captured-but-unclassified* document
 * because the existing drains key on rows that were never written. This lane
 * claims exactly that cohort ([DocumentClassificationStore.claimUnclassifiedCaptured]
 * — cross-tenant, V14 SECURITY DEFINER on PostgreSQL / portable SQL on H2)
 * and re-drives each through the pipeline's OWN entry points:
 *
 *  1. [ClassificationMatchingService.handle] with a text-less
 *     [OcrCompletedEvent] — the metadata stage parks PENDING, the classifier
 *     yields UNCLASSIFIED, the matcher yields UNMATCHED (no usable text), and
 *     the row is persisted + the `DOCUMENT_CLASSIFIED` pointer published.
 *  2. [ConfidenceEvaluationService.handle] with a synthetic
 *     [DocumentClassifiedEvent] — the confidence stage scores the document
 *     and enqueues it into the Staff Review Queue (the decision is
 *     UNMATCHED / PROCESSING_FAILED, both human-actionable), so the stranded
 *     document now surfaces with a clear "no OCR text / not classified"
 *     reason for staff to review and retry.
 *
 * Idempotent + safe: the classification upsert is latest-wins and the
 * confidence upsert is idempotent; the review-queue `upsertIfOpen` refreshes
 * an open item and leaves a decided one to the human. No OCR threshold or
 * client-matching floor is touched — the drain only routes already-retrieved,
 * already-captured documents through the existing pipeline.
 *
 * Both steps run under the claimed row's tenant context and ALWAYS clear it
 * afterwards (the scheduler thread is reused across ticks — D-017).
 */
@Service
class StrandedCaptureRecoveryDrainRunner(
    private val classificationStore: DocumentClassificationStore,
    private val metadataStore: com.nexora.capture.store.DocumentMetadataStore,
    private val classificationService: ClassificationMatchingService,
    private val confidenceService: ConfidenceEvaluationService,
    private val props: DocumentProcessingProperties
) {
    private val log = LoggerFactory.getLogger(StrandedCaptureRecoveryDrainRunner::class.java)

    /** One stranded-recovery tick: claim + re-drive every unclassified
     *  captured document. Exposed (and no-gate) so a test / ops re-drive can
     *  run exactly one tick. Returns the number of documents re-driven this
     *  tick. */
    @Scheduled(fixedDelayString = "\${nexora.capture.stranded-drain-poll-millis:30000}")
    fun strandedDrainTick() {
        if (!props.strandedDrainEnabled) return
        runStrandedDrainOnce()
    }

    fun runStrandedDrainOnce(): Int {
        if (!props.strandedDrainEnabled) {
            log.debug("stranded drain: disabled — skipping tick")
            return 0
        }
        val claimed = try {
            classificationStore.claimUnclassifiedCaptured(props.strandedDrainBatchSize)
        } catch (e: Exception) {
            log.warn("stranded drain: claim failed — retrying next tick: {}", e.message, e)
            return 0
        }
        var redriven = 0
        for (row in claimed) {
            TenantContext.set(row.tenantId, row.firmId)
            try {
                // Deterministic, occurrence-stable event id: a re-drive of the
                // same document is a refresh (latest-wins), never a duplicate.
                val ocrEventId = "stranded-drain-" + row.documentId

                // 0) Clear error message for the FAILED-OCR strand: the
                //    terminal-FAILED job's last_error is surfaced on a FAILED
                //    document_metadata row, which is the designated carrier the
                //    confidence stage reads (METADATA_FAILED: <errors>) — so the
                //    review-queue item names the actual OCR failure, not just
                //    "unmatched." The OCR-off strand (lastError == null) skips
                //    this: its metadata parks PENDING and it is enqueued as
                //    UNCLASSIFIED / UNMATCHED with the honest advisory reasons.
                //    A later successful re-OCR overwrites this row (latest-wins),
                //    so the failure is never sticky.
                if (!row.lastError.isNullOrBlank()) {
                    metadataStore.upsertExtraction(
                        documentId = row.documentId,
                        tenantId = row.tenantId,
                        firmId = row.firmId,
                        version = 1,
                        clientFileId = row.clientFileId,
                        ocrEventId = ocrEventId,
                        status = com.nexora.capture.domain.MetadataExtractionStatus.FAILED,
                        errors = "STRANDED_CAPTURE: OCR stage reported: " + row.lastError,
                        metadataJson = "{}",
                        provenanceJson = "{}",
                        textSha256 = null
                    )
                }

                // 1) Create the missing classification row + publish the
                //    pointer (the classifier + matcher run over no usable
                //    text → UNCLASSIFIED / UNMATCHED — the honest result).
                val ocrEvent = OcrCompletedEvent(
                    eventId = ocrEventId,
                    eventType = OcrCompletedEvent.EVENT_TYPE,
                    tenantId = row.tenantId,
                    firmId = row.firmId,
                    documentId = row.documentId,
                    version = 1,
                    clientFileId = row.clientFileId,
                    text = null,
                    ocr = null,
                    extractionStatus = "FAILED"
                )
                val clsRow = classificationService.handle(ocrEvent)

                // 2) Score it + enqueue to the Staff Review Queue (the direct
                //    call keeps the lane deterministic even without a broker;
                //    a published pointer in prod is an idempotent refresh).
                val classifiedEvent = DocumentClassifiedEvent(
                    eventId = ocrEventId,
                    eventType = DocumentClassifiedEvent.EVENT_TYPE,
                    tenantId = row.tenantId,
                    firmId = row.firmId,
                    documentId = row.documentId,
                    version = 1,
                    clientFileId = row.clientFileId,
                    classificationStatus = clsRow.classificationStatus ?: "UNCLASSIFIED",
                    matchingStatus = clsRow.matchingStatus ?: "UNMATCHED"
                )
                val evaluation = confidenceService.handle(classifiedEvent)
                redriven++
                log.info(
                    "stranded drain: document {} re-classified ({}/{}) -> {} (recovery)",
                    row.documentId, clsRow.classificationStatus, clsRow.matchingStatus,
                    evaluation.decision.name
                )
            } catch (e: Exception) {
                // A document that still cannot be re-driven stays claimed next
                // tick ONLY if it has no classification row — a failure that
                // wrote nothing. Bounded by the LIVE files row in the claim.
                log.warn(
                    "stranded drain: document {} re-drive failed — left for next tick: {}",
                    row.documentId, e.message, e
                )
            } finally {
                TenantContext.clear()
            }
        }
        return redriven
    }
}
