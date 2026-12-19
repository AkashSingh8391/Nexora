package com.nexora.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.classification.DocumentTypeClassifier
import com.nexora.capture.classification.DocumentTypeClassifier.ClassificationResult
import com.nexora.capture.config.ClientMatchingProperties
import com.nexora.capture.config.ClassificationProperties
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.event.DocumentClassifiedEvent
import com.nexora.capture.event.OcrCompletedEvent
import com.nexora.capture.extractor.DeterministicMetadataExtractor
import com.nexora.capture.extractor.OcrTextProvider
import com.nexora.capture.matching.ClientMatcher
import com.nexora.capture.matching.ClientMatchingStatus
import com.nexora.capture.matching.ClientMatchResult
import com.nexora.capture.config.DocumentProcessingProperties
import com.nexora.capture.matching.ClientRecordRepository
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.handler.annotation.Header
import org.springframework.stereotype.Service

/**
 * The document **classification + client-matching** stage — runs AFTER OCR /
 * metadata extraction (§1 pipeline: capture → OCR → metadata →
 * classification/matching → review/filing). It consumes the OCR output and
 * does NOT re-do OCR or metadata extraction: it reads the OCR event's `text`
 * (for classification) and the extracted entities (for matching), and it
 * persists its combined result idempotently.
 *
 * Trigger: `nexora.documents.ocr-completed` on its OWN consumer group
 * (`capture-classification`). The metadata stage already listens on that topic
 * under group `capture-service`; a DIFFERENT group means both stages receive
 * every OCR event (Kafka fans a topic out per group) instead of the two
 * load-balancing the one group and splitting the work.
 *
 * Per event (§7 "duplicate events do not create duplicate results"; §8):
 *  1. Bind [TenantContext]; re-validate ownership against the scoped
 *     `tenant_common.files` row (never trust the event's ids — §8).
 *  2. Classification: run [DocumentTypeClassifier] on the OCR `text` (+
 *     extracted title + filename-as-context, which is NEVER a signal, §6).
 *     If the event carries no inline text, the text is fetched through the
 *     reused [OcrTextProvider] (plain-text objects only) — no OCR is run here.
 *  3. Matching entities: derive from this OCR event's text when available;
 *     use the persisted [DocumentMetadataStore] row only when the event has no
 *     text. This prevents stale metadata from an earlier extraction attempt
 *     from hiding current client details.
 *  4. Client matching: [ClientMatcher] against the firm-scoped
 *     [ClientRecordRepository] + the owning client file (§3: no cross-firm, no
 *     new-client creation).
 *  5. Persist the combined result via [DocumentClassificationStore.upsert]
 *     (idempotent, latest-wins), storing the decision reasons (§6).
 *
 * A classification/matching failure NEVER touches the V28 document lifecycle
 * (§9) and NEVER writes to `tenant_common.clients` (read-only, §3).
 */
@Service
class ClassificationMatchingService(
    private val ocrTextProvider: OcrTextProvider,
    private val metadataStore: DocumentMetadataStore,
    private val clientRepo: ClientRecordRepository,
    private val classificationStore: DocumentClassificationStore,
    private val classificationProps: ClassificationProperties,
    private val matchingProps: ClientMatchingProperties,
    private val processingProps: DocumentProcessingProperties,
    private val objectMapper: ObjectMapper,
    private val kafkaTemplate: KafkaTemplate<String, String>,
    private val malformed: MalformedPayloadService
) {
    private val log = LoggerFactory.getLogger(ClassificationMatchingService::class.java)

    companion object {
        const val OCR_COMPLETED_TOPIC = "nexora.documents.ocr-completed"
        private const val CONSUMER_GROUP = "capture-classification"
        /** Bounded audit excerpt of the text the classification actually scanned. */
        const val EXCERPT_CHARS = 500
    }

    @KafkaListener(topics = [OCR_COMPLETED_TOPIC], groupId = CONSUMER_GROUP + "\${HAAWKS_CAPTURE_GROUP_SUFFIX:}")
    fun onOcrCompleted(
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
     * Classify + match + persist. Also the entry point tests use (no broker).
     * Returns the persisted row.
     */
    fun handle(event: OcrCompletedEvent): DocumentClassificationStore.ClassificationRow {
        TenantContext.set(event.tenantId, event.firmId)
        try {
            // 1) Ownership + accessibility: fail-closed if the document is not
            //    in this tenant AND this firm.
            val doc = metadataStore.findDocument(event.documentId, event.firmId)
                ?: run {
                    val row = terminalRow(event, "DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM")
                    publishClassified(event, row)
                    return row
                }

            // 2) Classification evidence text: the OCR `text`, else the reused
            //    plain-text provider. No OCR is run here (§9).
            val text = event.text?.takeIf { it.isNotBlank() }
                ?: runCatching { ocrTextProvider.retrieveText(doc.storageKey, doc.mimeType) }.getOrNull()
            val filename = doc.storageKey.substringAfterLast('/').ifBlank { null }

            // 3) Entities: the persisted metadata row when EXTRACTED (the
            //    metadata stage's source of truth), else the same pure
            //    extractor on this text (deterministic — REUSE, not a new OCR
            //    path). The extracted title feeds classification too.
            val entities = matchEntities(event, text)

            val classification = DocumentTypeClassifier.classify(
                evidence = DocumentTypeClassifier.ClassificationEvidence(
                    text = text,
                    title = entities.documentTitle,
                    filename = filename
                ),
                minConfidence = classificationProps.minConfidence,
                tieBand = classificationProps.tieBand
            )

            // 4) Candidate clients (firm-scoped) + the owning client file.
            val candidates = clientRepo.clientsForFirm(event.firmId)
            val owningClientId = event.clientFileId?.let { clientRepo.owningClientOfClientFile(it, event.firmId)?.id }

            // 5) Client matching (layered; firm-scoped; never creates a client).
            val matching = ClientMatcher.match(
                entities = entities.matchingEntities,
                candidates = candidates,
                props = matchingProps,
                owningClientId = owningClientId
            )

            // 6) Persist the combined result (idempotent, latest-wins, reasons
            //    stored on the matching side — §6).
            val clientName = when (matching.status) {
                ClientMatchingStatus.MATCHED, ClientMatchingStatus.REVIEW_REQUIRED -> matching.candidate?.name
                else -> null
            }
            val record = ClassificationRecord(
                documentId = event.documentId,
                classification = classification,
                clientMatching = matching,
                clientName = clientName,
                version = event.version
            )
            val resultJson = objectMapper.writeValueAsString(record)
            val excerpt = text?.take(EXCERPT_CHARS)

            val row = classificationStore.upsert(
                documentId = event.documentId,
                tenantId = event.tenantId,
                firmId = event.firmId,
                ocrEventId = event.eventId,
                documentType = classification.documentType?.name,
                category = classification.category?.name,
                classificationStatus = classification.status.name,
                classificationConfidence = classification.confidence,
                matchingStatus = matching.status.name,
                matchedClientId = matching.candidate?.id,
                matchingConfidence = matching.confidence,
                resultJson = resultJson,
                documentExcerpt = excerpt,
                errors = null
            )
            log.info(
                "classification: {} -> {} / {} ({} fields) for document {}",
                event.eventId, classification.status, matching.status,
                matching.matchedFields.size, event.documentId
            )

            // 7) Optional pointer event for the confidence/review-queue stage
            //    (the DB row is the source of truth; a missed event is
            //    recoverable — same convention as metadata-publish).
            publishClassified(event, row)

            return row
        } finally {
            TenantContext.clear()
        }
    }

    /** Publish the `DOCUMENT_CLASSIFIED` pointer when enabled; a failure
     *  never fails the classification (the row is already persisted). */
    private fun publishClassified(event: OcrCompletedEvent, row: DocumentClassificationStore.ClassificationRow) {
        if (!processingProps.classifiedPublishEnabled) return
        val out = DocumentClassifiedEvent(
            eventId = event.eventId,
            eventType = DocumentClassifiedEvent.EVENT_TYPE,
            tenantId = event.tenantId,
            firmId = event.firmId,
            documentId = event.documentId,
            version = event.version,
            clientFileId = event.clientFileId,
            classificationStatus = row.classificationStatus ?: "UNCLASSIFIED",
            matchingStatus = row.matchingStatus ?: "UNMATCHED",
            occurredAt = event.occurredAt
        )
        try {
            kafkaTemplate.send(DocumentClassifiedEvent.TOPIC, event.eventId, objectMapper.writeValueAsString(out))
        } catch (e: Exception) {
            log.warn(
                "classification: {} publish to {} failed (row is persisted): {}",
                event.eventId, DocumentClassifiedEvent.TOPIC, e.message
            )
        }
    }

    /**
     * The extracted entities for this document: the persisted metadata row
     * when it is EXTRACTED (the metadata stage's source of truth), else the
     * same pure extractor on the event text. Both paths are deterministic, so
     * a document always yields identical entities (REUSE, §7 — the extractor
     * object is the metadata stage's; nothing here re-implements it).
     */
    private fun matchEntities(event: OcrCompletedEvent, text: String?): ResolvedEntities {
        val persisted = metadataStore.byDocument(event.documentId, event.tenantId, event.firmId)
            ?.takeIf { it.status == MetadataExtractionStatus.EXTRACTED }
            ?.metadata(objectMapper)
        // OCR events carry the exact text for this processing occurrence.
        // Prefer deriving matching fields from that text over an older
        // persisted metadata row: metadata may have been produced by an
        // earlier extractor version or an earlier OCR attempt, and treating
        // any EXTRACTED row as current can turn a visible client name into
        // UNMATCHED/0. Persisted metadata remains the fallback for pointer
        // events that do not carry OCR text.
        val m = text?.takeIf { it.isNotBlank() }
            ?.let { DeterministicMetadataExtractor.extract(it).metadata }
            ?: persisted
            ?: DeterministicMetadataExtractor.extract(text).metadata
        return ResolvedEntities(
            documentTitle = m.documentTitle,
            matchingEntities = ClientMatcher.ExtractedEntities(
                clientName = m.clientName,
                companyName = m.companyName,
                companyRegistrationNumber = m.companyRegistrationNumber,
                clientReferenceNumber = m.clientReferenceNumber,
                postcodes = m.postcodes,
                emails = m.emails,
                phones = m.phones
            )
        )
    }

    private data class ResolvedEntities(
        val documentTitle: String?,
        val matchingEntities: ClientMatcher.ExtractedEntities
    )

    /** Fail-closed row for a document we do not own (§8). */
    private fun terminalRow(event: OcrCompletedEvent, reason: String): DocumentClassificationStore.ClassificationRow {
        val unclassified = ClassificationResult(
            documentType = null,
            category = null,
            status = com.nexora.capture.classification.ClassificationStatus.UNCLASSIFIED,
            confidence = 0.0,
            reasons = listOf("SKIPPED: $reason — ownership not verified, no classification/matching run")
        )
        val unmatched = ClientMatchResult(
            status = ClientMatchingStatus.UNMATCHED,
            reasons = listOf("SKIPPED: $reason — no client lookup performed (fail-closed)")
        )
        val record = ClassificationRecord(event.documentId, unclassified, unmatched, null, event.version)
        return classificationStore.upsert(
            documentId = event.documentId,
            tenantId = event.tenantId,
            firmId = event.firmId,
            ocrEventId = event.eventId,
            documentType = null,
            category = null,
            classificationStatus = unclassified.status.name,
            classificationConfidence = 0.0,
            matchingStatus = unmatched.status.name,
            matchedClientId = null,
            matchingConfidence = 0.0,
            resultJson = objectMapper.writeValueAsString(record),
            documentExcerpt = null,
            errors = reason
        )
    }

    private fun parse(payload: String): Parsed<OcrCompletedEvent> = try {
        val e = objectMapper.readValue(payload, OcrCompletedEvent::class.java)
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

/**
 * The persisted `result` JSONB — the §5 "Combined Processing Output":
 *
 *  { documentId, classification{documentType,category,status,confidence},
 *    clientMatching{status,clientId,clientName,confidence,matchedFields} }
 */
data class ClassificationRecord(
    val documentId: String,
    val classification: ClassificationResult,
    val clientMatching: ClientMatchResult,
    /** The winning client's display name (null unless MATCHED / REVIEW_REQUIRED). */
    val clientName: String?,
    val version: Int
)
