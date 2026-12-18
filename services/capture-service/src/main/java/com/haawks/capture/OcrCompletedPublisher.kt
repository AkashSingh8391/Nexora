package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.event.OcrCompletedEvent
import com.haawks.capture.event.OCR_COMPLETED_TOPIC
import com.haawks.capture.event.OcrProvenance
import com.haawks.capture.store.ExtractionResultStore.OcrExtractionRecord
import com.haawks.capture.store.ProcessingJob
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import java.time.Instant

/**
 * The `OCR_COMPLETED` producer (P0-2) — the missing other half of the OCR
 * pipeline's event contract. The consumers ([OcrMetadataExtractionService],
 * [ClassificationMatchingService]) have existed on
 * `haawks.documents.ocr-completed` since Sprint 4 with no producer: the
 * pipeline persisted the extraction result and stopped, so the downstream
 * metadata / classification / review stages never saw the OCR stage complete.
 *
 * Invariants (P0-2 "publish only after successful persistence"):
 *  - The event is published ONLY after the structured result is durably
 *    written to `tenant_common.extraction_results` — the caller passes the
 *    store's returned row id (`extractionResultId`). A null id is the
 *    UNIQUE-index duplicate no-op and is never announced.
 *  - Never for a FAILED extraction: a failed result is a terminal job
 *    failure; announcing it "completed" would drive the metadata /
 *    classification stages off a result with no usable text. Only
 *    SUCCESS / PARTIAL are published (PARTIAL still carries the pages that
 *    did extract — usable text, and the provenance records the page math).
 *  - `text` on the event is the STORED result's combined text and `ocr` its
 *    provenance — the downstream stages read exactly these fields, so they
 *    consume what actually persisted, never a fresher/unverified copy.
 *  - Soft-fail (the `publishExtracted` / `publishClassified` convention): a
 *    Kafka failure is logged, never re-thrown — the DB row is the source of
 *    truth and a missed event is recoverable (a re-drive of the job
 *    re-announces; the consumers are idempotent, so a replay is a refresh,
 *    not a duplicate). Downstream processing is never silently lost.
 *
 * Security (§8 "do not expose extracted client data in application logs"):
 *  the combined text is NEVER logged — only event ids, page counts and
 *  statuses. Tenant/firm ids come from the [job] row (itself bound to the
 *  event's tenant/firm, verified by the pipeline's fetch + ownership
 *  cross-check), never from client input.
 */
@Service
class OcrCompletedPublisher(
    private val kafkaTemplate: KafkaTemplate<String, String>,
    private val props: DocumentProcessingProperties,
    private val objectMapper: ObjectMapper
) {
    private val log = LoggerFactory.getLogger(OcrCompletedPublisher::class.java)

    companion object {
        const val TOPIC = OCR_COMPLETED_TOPIC
        /** The engine label recorded on the provenance. */
        private const val PROVIDER = "hybrid-ocr"
        private const val MODEL = "native-pdf+tesseract"
    }

    /**
     * Announce a RETRIEVED document to the downstream stages when OCR did
     * NOT yield a usable stored result — the `Skipped` (OCR lane disabled)
     * and `Terminal` (engine failed / unsupported type) pipeline outcomes.
     *
     * Why this exists: the pipeline's downstream stages (metadata →
     * classification → confidence → review-queue) are triggered ONLY by an
     * [OCR_COMPLETED] event, and [publish] refuses to fire for a FAILED
     * result. So a document whose OCR was skipped or terminally failed
     * otherwise never reached classification / confidence / the review
     * queue — it silently stranded in the General Inbox with no queue row.
     * Publishing a text-less completion event here drives the chain to run
     * with `text = null`: the metadata stage parks PENDING, classification
     * yields UNCLASSIFIED / UNMATCHED, and the confidence stage enqueues the
     * document as needing a human — the intended "failed docs surface for
     * review" behaviour. No OCR threshold or matching floor is touched.
     *
     * @param rec an optional PERSISTED result (the Terminal case stores a
     *   FAILED row) whose combined text, if any, is carried so a partial
     *   extraction still reaches the classifier. `null` for `Skipped`
     *   (no row was written).
     */
    fun publishUnreadable(job: ProcessingJob, rec: OcrExtractionRecord?, reason: String): Boolean {
        if (!props.ocrCompletedPublishEnabled) {
            log.debug("ocr-unreadable: {} announce skipped (feature off)", job.eventId)
            return false
        }
        // The unreadable announcement is a RECOVERY signal, not a "persisted
        // SUCCESS result": we deliberately do NOT fabricate an
        // `extractionResultId` (we may not even hold the FAILED row's id), and
        // we carry `extractionStatus = "FAILED"` so any reader sees the true
        // state. Downstream stages read `text` / `ocr` / ids (not these two
        // fields) to decide, so this is faithful and additive-only.
        val text = rec?.combinedText?.takeIf { it.isNotBlank() }
        val event = OcrCompletedEvent(
            eventId = job.eventId,
            eventType = OcrCompletedEvent.EVENT_TYPE,
            tenantId = job.tenantId,
            firmId = job.firmId,
            documentId = job.documentId,
            version = 1,
            clientFileId = job.clientFileId,
            sha256 = job.verifiedSha256,
            text = text,
            ocr = OcrProvenance(
                provider = PROVIDER,
                model = MODEL,
                pages = rec?.totalPages,
                confidence = rec?.avgConfidence
            ),
            extractionResultId = null,
            extractionStatus = "FAILED"
        )
        try {
            val payload = objectMapper.writeValueAsString(event)
            kafkaTemplate.send(TOPIC, event.eventId, payload).whenComplete { _, failure ->
                if (failure != null) {
                    // Soft-fail observability only: downstream is idempotent,
                    // so a missed announcement is a recoverable no-op, never
                    // a re-queue. A text-less event is the *recovery* itself.
                    log.warn(
                        "ocr-unreadable: {} announce to {} failed after accept (reason={}): {}",
                        event.eventId, TOPIC, reason, failure.message
                    )
                }
            }
            log.info(
                "ocr-unreadable: {} announced for classification (reason={}, text={} — routes to review queue)",
                event.eventId, reason, text != null
            )
            return true
        } catch (e: Exception) {
            log.warn(
                "ocr-unreadable: {} announce to {} failed (reason={}): {}",
                event.eventId, TOPIC, reason, e.message
            )
            return false
        }
    }

    /**
     * Publish the completion event for a PERSISTED extraction result.
     *
     * @param rec the stored record (status / pages / confidence / text of
     *  the persisted row).
     * @param extractionResultId the row id returned by
     *  [com.haawks.capture.store.ExtractionResultStore.store] — `null`
     *  means the (tenant, event) already had a stored result (duplicate
     *  no-op) and is therefore NOT re-announced.
     * @return true when a Kafka send was issued; false when skipped
     *  (feature off, duplicate, or a FAILED result) or the send failed.
     */
    fun publish(job: ProcessingJob, rec: OcrExtractionRecord, extractionResultId: String?): Boolean {
        if (!props.ocrCompletedPublishEnabled) {
            log.debug("ocr-completed: {} publish skipped (feature off)", job.eventId)
            return false
        }
        // Duplicate no-op: this (tenant, event) was already stored by an
        // earlier occurrence — the original store owned the announcement.
        if (extractionResultId == null) {
            log.debug("ocr-completed: {} duplicate store — no event", job.eventId)
            return false
        }
        // A FAILED extraction is a terminal job failure, never "completed".
        if (rec.status == "FAILED") {
            log.warn("ocr-completed: {} FAILED result — no completion event (terminal)", job.eventId)
            return false
        }

        val event = OcrCompletedEvent(
            eventId = job.eventId,
            eventType = OcrCompletedEvent.EVENT_TYPE,
            tenantId = job.tenantId,
            firmId = job.firmId,
            documentId = job.documentId,
            version = 1,
            clientFileId = job.clientFileId,
            sha256 = job.verifiedSha256,
            text = rec.combinedText,
            ocr = OcrProvenance(
                provider = PROVIDER,
                model = MODEL,
                pages = rec.totalPages,
                confidence = rec.avgConfidence
            ),
            extractionResultId = extractionResultId,
            extractionStatus = rec.status,
            occurredAt = Instant.now()
        )
        try {
            val payload = objectMapper.writeValueAsString(event)
            // Key = the event id: one partition per occurrence, so a replay
            // of the same capture lands in order next to its first delivery.
            kafkaTemplate.send(TOPIC, event.eventId, payload).whenComplete { _, failure ->
                // F-3: `send` accepts the record synchronously and delivers
                // it on the producer's I/O thread — an accepted-but-failed
                // delivery was previously invisible (the catch below only
                // sees synchronous rejections). The soft-fail contract still
                // stands: the persisted row is the source of truth, a
                // re-drive re-announces, and consumers are idempotent — so
                // this is observability only, never a re-queue.
                if (failure != null) {
                    log.warn(
                        "ocr-completed: {} delivery to {} failed after accept (row persisted, event recoverable): {}",
                        event.eventId, TOPIC, failure.message
                    )
                }
            }
            log.info(
                "ocr-completed: {} accepted for publish to {} (result={}, status={}, pages={}, confidence={})",
                event.eventId, TOPIC, extractionResultId, rec.status, rec.totalPages, rec.avgConfidence
            )
            return true
        } catch (e: Exception) {
            // Soft-fail: the persisted row is the source of truth; the event
            // is a hint (a re-drive re-announces without re-running OCR).
            log.warn(
                "ocr-completed: {} publish to {} failed (row persisted, event recoverable): {}",
                event.eventId, TOPIC, e.message
            )
            return false
        }
    }
}
