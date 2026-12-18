package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.confidence.ConfidenceEvaluation
import com.haawks.capture.confidence.ConfidenceEvaluator
import com.haawks.capture.confidence.ConfidenceRecord
import com.haawks.capture.confidence.Evidence
import com.haawks.capture.confidence.ProcessingDecision
import com.haawks.capture.confidence.ReviewBlock
import com.haawks.capture.config.ConfidenceProperties
import com.haawks.capture.domain.MetadataExtractionStatus
import com.haawks.capture.event.DocumentClassifiedEvent
import com.haawks.capture.review.ReviewAuditRecorder
import com.haawks.capture.store.DocumentClassificationStore
import com.haawks.capture.store.DocumentConfidenceStore
import com.haawks.capture.store.DocumentMetadataStore
import com.haawks.capture.store.DocumentReviewQueueStore
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.handler.annotation.Header
import org.springframework.stereotype.Service

/**
 * The **confidence evaluation + review-queue** stage (§2–§5 of the
 * confidence/review task) — runs AFTER classification / client matching.
 *
 * It consumes `haawks.documents.classified` (the pointer event the
 * classification stage publishes; [DocumentClassifiedEvent]) on its OWN
 * consumer group (`capture-confidence`) — the DB rows are the source of
 * truth, the event is the trigger, so every classified document is
 * evaluated exactly as many times as it was classified (idempotent:
 * re-evaluation refreshes the rows, §7).
 *
 * Per event:
 *  1. Bind [TenantContext]; re-read the authoritative rows —
 *     `document_classification` (the upstream result + reasons),
 *     `document_metadata` (OCR quality + extracted entities), and the
 *     scoped `files` row (ownership + original filename). A missing
 *     upstream row or an ownership failure → [ProcessingDecision.PROCESSING_FAILED].
 *  2. Run the pure [ConfidenceEvaluator] — gate-based, the two confidences
 *     stay separate, every decision is explainable (§2/§3).
 *  3. Persist the confidence row (idempotent upsert, latest-wins).
 *  4. Every owned document whose decision is NOT AUTO_PROCESS (AMBIGUOUS /
 *     UNMATCHED / REVIEW_REQUIRED / PROCESSING_FAILED) lands in the Staff
 *     Review Queue ([DocumentReviewQueueStore.upsertIfOpen] — an open item
 *     is refreshed, a decided item is left to the human, §5) and a
 *     `document_review.enqueued` audit event is sealed into the shared
 *     tamper-evident chain. Under the match-dominant auto-file rule a
 *     single strong client match auto-processes even when a quality gate
 *     fails, so it SKIPS the queue and goes straight to the auto-file
 *     placement (step 6) — which is why it must not be enqueued: a queue
 *     row would wedge the FilingService's queue-lane lookups against a
 *     document that never needs a human. Upstream failures are queued for
 *     staff follow-up; non-owned documents remain fail-closed and are not
 *     disclosed.
 *
 * Nothing here touches the V28 document lifecycle (§9) or the clients
 * table (read-only, via the upstream row's stored candidate — §3 of the
 * classification task). Automatic Filing / Search Indexing are NOT done.
 */
@Service
class ConfidenceEvaluationService(
    private val classificationStore: DocumentClassificationStore,
    private val metadataStore: DocumentMetadataStore,
    private val confidenceStore: DocumentConfidenceStore,
    private val reviewQueue: DocumentReviewQueueStore,
    private val audit: ReviewAuditRecorder,
    private val confidenceProps: ConfidenceProperties,
    private val objectMapper: ObjectMapper,
    private val processingProps: com.haawks.capture.config.DocumentProcessingProperties,
    private val malformed: MalformedPayloadService,
    /** The auto-file placement path (§7 "high-confidence items file automatically").
     *  Wired (never null) in the app; `null` in the broker-free unit tests that
     *  build the service directly. The placement only runs when the
     *  [filingProps] auto-file switch is ON — the business-approval gate. */
    private val filingService: com.haawks.capture.filing.FilingService? = null,
    private val filingProps: com.haawks.capture.filing.FilingProperties? = null
) {
    private val log = LoggerFactory.getLogger(ConfidenceEvaluationService::class.java)

    companion object {
        const val CLASSIFIED_TOPIC = DocumentClassifiedEvent.TOPIC
        private const val CONSUMER_GROUP = "capture-confidence"
        /** Bounded queue-item reason (the full reasons stay in the confidence row). */
        private const val QUEUE_REASON_CHARS = 500
    }

    @KafkaListener(topics = [CLASSIFIED_TOPIC], groupId = CONSUMER_GROUP + "\${HAAWKS_CAPTURE_GROUP_SUFFIX:}")
    fun onDocumentClassified(
        payload: String,
        @Header(KafkaHeaders.RECEIVED_TOPIC) topic: String,
        @Header(KafkaHeaders.PARTITION, required = false) partition: Int?,
        @Header(KafkaHeaders.OFFSET, required = false) offset: Long?
    ) {
        when (val parsed = parse(payload)) {
            is Parsed.Ok -> handle(parsed.event)
            is Parsed.Malformed -> malformed.handle(
                topic = topic, partition = partition, offset = offset,
                payload = payload, reason = parsed.reason, dlqEnabled = processingProps.dlqEnabled
            )
        }
    }

    /**
     * Evaluate + persist + enqueue (when required). Also the entry point
     * tests use (no broker). Returns the confidence evaluation.
     */
    fun handle(event: DocumentClassifiedEvent): ConfidenceEvaluation {
        TenantContext.set(event.tenantId, event.firmId)
        try {
            // 1) Ownership + original filename — FAIL-CLOSED FIRST (§8 "never
            //    trust the event ids"): the document must exist in the acting
            //    (tenant, firm). A lying/corrupted event pointing at another
            //    tenant's document writes NOTHING — not even a terminal row.
            val doc = metadataStore.findDocument(event.documentId, event.firmId)
                ?: run {
                    log.warn(
                        "confidence: {} document {} not owned by firm {} — refusing to evaluate (fail-closed)",
                        event.eventId, event.documentId, event.firmId
                    )
                    return ConfidenceEvaluator.evaluate(
                        ConfidenceEvaluator.EvaluationInput(
                            documentId = event.documentId,
                            classification = null, matching = null,
                            ocrQuality = null, metadata = null,
                            upstreamErrors = "DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM: " +
                                "the document is not in this tenant/firm — no evaluation written"
                        ),
                        confidenceProps
                    )
                }

            // 2) Authoritative upstream rows (all scoped to the acting tenant).
            val classificationRow = classificationStore.byDocument(event.documentId, event.tenantId, event.firmId)
            val classificationRecord = classificationRow?.let { parseRecord(it.resultJson) }

            // 3) Metadata: OCR quality + extracted entities (the evaluation
            //    evidence), with its terminal error as an upstream signal.
            val metaRow = metadataStore.byDocument(event.documentId, event.tenantId, event.firmId)
            val metadata = metaRow?.takeIf { it.status == MetadataExtractionStatus.EXTRACTED }?.let {
                it.metadata(objectMapper)
            }
            val ocrQuality = metaRow?.provenance(objectMapper)?.confidence
            val upstreamErrors = when {
                metaRow != null && metaRow.status == MetadataExtractionStatus.FAILED ->
                    "METADATA_FAILED: " + metaRow.errors
                metaRow == null -> null // absent metadata is evidence, not an upstream failure
                else -> null
            }

            val input = ConfidenceEvaluator.EvaluationInput(
                documentId = event.documentId,
                classification = classificationRecord?.classification,
                matching = classificationRecord?.clientMatching,
                ocrQuality = ocrQuality,
                metadata = metadata,
                upstreamErrors = upstreamErrors
            )

            val evaluated = if (classificationRow == null) {
                // No upstream classification row → required processing could
                // not be completed: a terminal row, not a queue item (§3).
                ConfidenceEvaluator.evaluate(
                    input.copy(upstreamErrors = "CLASSIFICATION_ROW_MISSING: no classification result available"),
                    confidenceProps
                )
            } else {
                // Fold the upstream row's terminal error into the evaluation.
                val rowErrors = classificationRow.errors?.takeIf { it.isNotEmpty() }
                val effInput = input.copy(
                    upstreamErrors = upstreamErrors ?: rowErrors?.let { "CLASSIFICATION_ERRORS: $it" }
                )
                ConfidenceEvaluator.evaluate(effInput, confidenceProps)
            }

            // Under the match-dominant auto-file rule, a single strong client
            // match (≥ auto floor) is an AUTO_PROCESS even when a quality
            // gate (classification / OCR / metadata / conflict) fails — those
            // failures are advisory and only shape placement depth. The
            // Review Queue now receives ONLY the genuinely-uncertain documents:
            // AMBIGUOUS / UNMATCHED, or a match BELOW the auto floor with a
            // failing gate. Upstream failures are queued for staff follow-up;
            // non-owned documents remain fail-closed and are not disclosed.
            val evaluation = evaluated

            // 4) Persist the confidence row (idempotent, latest-wins).
            val record = ConfidenceRecord(
                documentId = event.documentId,
                confidenceEvaluation = ConfidenceEvaluation.Block(
                    classificationConfidence = evaluation.classificationConfidence,
                    clientMatchingConfidence = evaluation.clientMatchingConfidence,
                    overallDecision = evaluation.decision.name,
                    reasons = evaluation.reasons
                ),
                evidence = evaluation.evidence,
                review = ReviewBlock(
                    // The §6 review state this document enters as a direct
                    // consequence of the evaluation: AUTO-processed (no queue
                    // item), PENDING (a queue item exists), or a PROCESSING_FAILED
                    // marker (also queued for staff follow-up).
                    status = when (evaluation.decision) {
                        ProcessingDecision.AUTO_PROCESS -> "AUTO_PROCESSED"
                        ProcessingDecision.PROCESSING_FAILED -> "PROCESSING_FAILED"
                        else -> "PENDING"
                    },
                    suggestedClientId = suggestedClientId(classificationRecord)
                ),
                upstream = classificationRecord
            )
            confidenceStore.upsert(
                documentId = event.documentId,
                tenantId = event.tenantId,
                firmId = event.firmId,
                ocrEventId = event.eventId,
                decision = evaluation.decision.name,
                classificationConfidence = evaluation.classificationConfidence,
                matchingConfidence = evaluation.clientMatchingConfidence,
                resultJson = objectMapper.writeValueAsString(record)
            )

            // 5) Staff Review Queue: every owned document that failed a gate
            //    is visible for follow-up, including upstream processing
            //    failures. AUTO_PROCESS needs no review item. An open item
            //    is refreshed with the new snapshot; a decided item is left
            //    alone (decisions are human, §5).
            if (evaluation.decision != ProcessingDecision.AUTO_PROCESS) {
                enqueue(event, evaluation, classificationRecord, doc, metadata, doc?.originalName)
            }

            // 6) AUTO-FILE main line (§7 "only eligible high-confidence
            //    documents should proceed through automatic filing"): an
            //    AUTO_PROCESS document skips the review queue AND is placed
            //    now — but ONLY when the business-approval gate
            //    (`filing.auto-file-enabled`, `CAPTURE_FILING_AUTO_FILE_ENABLED`)
            //    is ON. When OFF, nothing is placed; the
            //    V10 auto-file drain + the queue lane are the recovery paths.
            //    A placement failure NEVER fails the evaluation: the filing
            //    record carries the reason + a safe retry (no false success).
            if (evaluation.decision == ProcessingDecision.AUTO_PROCESS) {
                autoFile(event)
            }

            log.info(
                "confidence: {} -> {} for document {} (class={} match={})",
                event.eventId, evaluation.decision, event.documentId,
                evaluation.classificationConfidence, evaluation.clientMatchingConfidence
            )
            return evaluation
        } finally {
            TenantContext.clear()
        }
    }

    /**
     * Place an AUTO-processed document into its matched client file — the
     * §7 "high-confidence items file automatically" main line. Runs only
     * when the auto-file switch is ON (enabled by default and configurable
     * for deployments/tests). [FilingService.fileAutoProcessed]
     * re-derives the destination from the pipeline's OWN stored rows
     * (classification + confidence + metadata) and is fail-closed: no
     * matched client / no file / no year / no category is recorded, never
     * guessed. The placement is best-effort HERE — a failure is recorded on
     * the filing record (retryable by the V10 drain or a staff trigger) and
     * the confidence evaluation + its audit trail stand regardless.
     */
    private fun autoFile(event: DocumentClassifiedEvent) {
        val filingSvc = filingService ?: return
        if (filingProps?.autoFileEnabled != true) return
        try {
            val outcome = filingSvc.fileAutoProcessed(event.tenantId, event.firmId, event.documentId)
            log.info(
                "confidence: auto-file {} for document {} -> {} ({})",
                event.eventId, event.documentId, outcome.status, outcome.reason
            )
        } catch (e: Exception) {
            // No false success: the decision stands; the filing record
            // carries the failure for a safe retry (§8).
            log.warn(
                "auto-file for document {} failed — recorded for retry: {}",
                event.documentId, e.message, e
            )
        }
    }

    /** Enqueue / refresh the review-queue item + seal the audit event. */
    private fun enqueue(
        event: DocumentClassifiedEvent,
        evaluation: ConfidenceEvaluation,
        record: ClassificationRecord?,
        doc: DocumentMetadataStore.OwnedDocument?,
        metadata: com.haawks.capture.domain.DocumentMetadata?,
        originalFilename: String?
    ) {
        val suggested = suggestedClientId(record)
        val reason = evaluation.reasons.joinToString(" ").take(QUEUE_REASON_CHARS)
        val enqueued = reviewQueue.upsertIfOpen(
            documentId = event.documentId,
            tenantId = event.tenantId,
            firmId = event.firmId,
            originalFilename = originalFilename,
            documentType = record?.classification?.documentType?.name,
            category = record?.classification?.category?.name,
            metadataJson = metadata?.let { objectMapper.writeValueAsString(it) } ?: "{}",
            classificationConfidence = evaluation.classificationConfidence,
            clientMatchingConfidence = evaluation.clientMatchingConfidence,
            suggestedClientId = suggested,
            reviewReason = "${evaluation.decision.name}: $reason"
        )
        if (enqueued != null && enqueued.status.isOpen) {
            audit.record(
                action = ReviewAuditRecorder.Actions.REVIEW_ENQUEUED,
                resourceType = "document_review",
                details = mapOf(
                    "documentId" to event.documentId,
                    "firmId" to event.firmId,
                    "decision" to evaluation.decision.name,
                    "suggestedClientId" to suggested
                ),
                actorUserId = null,
                resourceId = event.documentId
            )
        }
    }

    /** The matcher's candidate id — MATCHED/REVIEW_REQUIRED (single) or the
     *  first AMBIGUOUS candidate (a suggestion only, §4 "Suggested client"). */
    private fun suggestedClientId(record: ClassificationRecord?): String? =
        record?.clientMatching?.let { it.candidate?.id ?: it.candidates.firstOrNull()?.id }

    private fun parseRecord(json: String): ClassificationRecord? =
        try { objectMapper.readValue(json, ClassificationRecord::class.java) }
        catch (_: Exception) { null }

    private fun parse(payload: String): Parsed<DocumentClassifiedEvent> = try {
        val e = objectMapper.readValue(payload, DocumentClassifiedEvent::class.java)
        when {
            e.eventId.isBlank() || e.tenantId.isBlank() ||
                e.firmId.isBlank() || e.documentId.isBlank() ->
                Parsed.Malformed(MalformedPayloadService.Reason.MISSING_REQUIRED_KEYS)
            else -> Parsed.Ok(e)
        }
    } catch (_: Exception) {
        Parsed.Malformed(MalformedPayloadService.Reason.PARSE_FAILED)
    }
}
