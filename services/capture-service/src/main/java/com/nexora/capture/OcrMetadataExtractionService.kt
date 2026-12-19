package com.nexora.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.domain.ExtractionProvenance
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.event.MetadataExtractedEvent
import com.nexora.capture.event.OcrCompletedEvent
import com.nexora.capture.extractor.DeterministicMetadataExtractor
import com.nexora.capture.extractor.OcrTextProvider
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.messaging.handler.annotation.Header
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.stereotype.Service
import java.time.Instant

/**
 * The `OCR_COMPLETED` Kafka consumer + metadata-extraction worker (§2–§5).
 *
 * It does NOT run OCR (§11): it consumes the OCR *output* (the event's `text`
 * field, or — when absent — a plain-text object via [OcrTextProvider]), runs
 * the deterministic extractor, validates ownership, persists the structured
 * result to `tenant_common.document_metadata` (idempotent, latest-wins) and
 * optionally publishes a small pointer event for the next stages (§7).
 *
 * Pipeline per event:
 *   1. Parse JSON → [OcrCompletedEvent]. Malformed = terminal no-op.
 *   2. Bind [TenantContext]; re-validate ownership against the scoped
 *      `tenant_common.files` row (never trust the event's tenant/firm — §8).
 *   3. Resolve the text: event `text` first, else the provider (text-only).
 *   4. No usable text → park as PENDING (re-drainable, not a failure).
 *   5. Deterministic extraction (pure; a caller can memoise per text-sha256).
 *   6. Persist (idempotent upsert); optionally publish the pointer event.
 *
 * A failure here NEVER touches the V28 document lifecycle — the document
 * stays captured; only the metadata row records the outcome.
 */
@Service
class OcrMetadataExtractionService(
    private val store: DocumentMetadataStore,
    private val textProvider: OcrTextProvider,
    private val props: com.nexora.capture.config.DocumentProcessingProperties,
    private val objectMapper: ObjectMapper,
    private val kafkaTemplate: KafkaTemplate<String, String>,
    private val malformed: MalformedPayloadService
) {
    private val log = LoggerFactory.getLogger(OcrMetadataExtractionService::class.java)

    companion object {
        const val OCR_COMPLETED_TOPIC = "nexora.documents.ocr-completed"
        const val METADATA_EXTRACTED_TOPIC = "nexora.documents.metadata-extracted"
    }

    @KafkaListener(topics = [OCR_COMPLETED_TOPIC], groupId = "capture-service" + "\${HAAWKS_CAPTURE_GROUP_SUFFIX:}")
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
                payload = payload, reason = parsed.reason, dlqEnabled = props.dlqEnabled
            )
        }
    }

    /**
     * Event → validate → extract → persist → (optional) publish. Also the
     * entry point for the PENDING drain and tests (no broker required).
     *
     * Returns the terminal status the attempt ended in (PENDING when there
     * was no text yet, EXTRACTED on success, FAILED on a terminal error).
     */
    fun handle(event: OcrCompletedEvent): MetadataExtractionStatus {
        TenantContext.set(event.tenantId, event.firmId)
        try {
            // 1) Ownership + accessibility: the document must exist in this
            //    tenant AND this firm. Never trust the event's ids — a scoped
            //    lookup that finds nothing fails closed (no cross-tenant read).
            val doc = store.findDocument(event.documentId, event.firmId)
            if (doc == null) {
                val status = store.upsertExtraction(
                    documentId = event.documentId,
                    tenantId = event.tenantId,
                    firmId = event.firmId,
                    version = event.version,
                    clientFileId = event.clientFileId,
                    ocrEventId = event.eventId,
                    status = MetadataExtractionStatus.FAILED,
                    errors = "DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM",
                    metadataJson = "{}",
                    provenanceJson = provenanceJson(event),
                    textSha256 = null
                ).status
                log.warn(
                    "metadata: {} FAILED — document {} not found / not owned by firm {}",
                    event.eventId, event.documentId, event.firmId
                )
                return status
            }

            // 2) Resolve the text under extraction.
            val text = event.text?.takeIf { it.isNotBlank() }
                ?: runCatching { textProvider.retrieveText(doc.storageKey, doc.mimeType) }.getOrNull()
            val source = when {
                event.text?.isNotBlank() == true -> OcrTextProvider.SOURCE_EVENT
                text != null -> OcrTextProvider.SOURCE_PLAIN_TEXT
                else -> OcrTextProvider.SOURCE_NONE
            }

            // 3) No usable text → park as PENDING (re-drainable), not a failure.
            if (text == null) {
                val status = store.upsertExtraction(
                    documentId = event.documentId,
                    tenantId = event.tenantId,
                    firmId = event.firmId,
                    version = event.version,
                    clientFileId = event.clientFileId,
                    ocrEventId = event.eventId,
                    status = MetadataExtractionStatus.PENDING,
                    errors = null,
                    metadataJson = "{}",
                    provenanceJson = provenanceJson(event),
                    textSha256 = null
                ).status
                log.info("metadata: {} PENDING — no text yet for document {}", event.eventId, event.documentId)
                return status
            }

            // 4) Deterministic extraction (pure, memoisable per text-sha256;
            //    capped at maxTextChars so a huge document can't block the consumer).
            val result = DeterministicMetadataExtractor.extract(text, null, props.maxTextChars)
            val metadataJson = objectMapper.writeValueAsString(result.metadata)
            val provenance = ExtractionProvenance(
                provider = event.ocr?.provider,
                model = event.ocr?.model,
                pages = event.ocr?.pages,
                confidence = event.ocr?.confidence,
                source = source,
                mimeType = doc.mimeType,
                textSha256 = result.cacheKey
            )
            val provenanceJson = objectMapper.writeValueAsString(provenance)

            val status = store.upsertExtraction(
                documentId = event.documentId,
                tenantId = event.tenantId,
                firmId = event.firmId,
                version = event.version,
                clientFileId = event.clientFileId,
                ocrEventId = event.eventId,
                status = MetadataExtractionStatus.EXTRACTED,
                errors = null,
                metadataJson = metadataJson,
                provenanceJson = provenanceJson,
                textSha256 = result.cacheKey
            ).status

            log.info(
                "metadata: {} EXTRACTED ({} fields, {} missing, {} flags) for document {}",
                event.eventId, result.fieldsExtracted, result.fieldsMissing,
                result.metadata.flags.size, event.documentId
            )

            // 5) Optional pointer event for the next stages (§7). A publish
            //    failure never fails the extraction (the row is persisted).
            publishExtracted(event, result, status)
            return status
        } catch (e: Exception) {
            // Terminal internal error: record it on the row, keep the document
            // lifecycle untouched.
            log.error("metadata: {} failed for document {}", event.eventId, event.documentId, e)
            return try {
                store.upsertExtraction(
                    documentId = event.documentId,
                    tenantId = event.tenantId,
                    firmId = event.firmId,
                    version = event.version,
                    clientFileId = event.clientFileId,
                    ocrEventId = event.eventId,
                    status = MetadataExtractionStatus.FAILED,
                    errors = "EXTRACTION_FAILED: ${e.message?.take(200)}",
                    metadataJson = "{}",
                    provenanceJson = provenanceJson(event),
                    textSha256 = null
                ).status
            } catch (_: Exception) {
                MetadataExtractionStatus.FAILED
            }
        } finally {
            TenantContext.clear()
        }
    }

    private fun publishExtracted(event: OcrCompletedEvent, result: DeterministicMetadataExtractor.Result, status: MetadataExtractionStatus) {
        if (!props.metadataPublishEnabled) return
        val out = MetadataExtractedEvent(
            eventId = event.eventId,
            eventType = MetadataExtractedEvent.EVENT_TYPE,
            tenantId = event.tenantId,
            firmId = event.firmId,
            documentId = event.documentId,
            version = event.version,
            clientFileId = event.clientFileId,
            clientName = result.metadata.clientName,
            companyName = result.metadata.companyName,
            companyRegistrationNumber = result.metadata.companyRegistrationNumber,
            documentDate = result.metadata.documentDate,
            status = status.name,
            occurredAt = event.occurredAt ?: Instant.now()
        )
        try {
            kafkaTemplate.send(METADATA_EXTRACTED_TOPIC, event.eventId, objectMapper.writeValueAsString(out))
        } catch (e: Exception) {
            // Non-fatal: the DB row is the source of truth; the event is a hint.
            log.warn("metadata: {} publish to {} failed (row is persisted): {}", event.eventId, METADATA_EXTRACTED_TOPIC, e.message)
        }
    }

    private fun provenanceJson(event: OcrCompletedEvent): String {
        val p = ExtractionProvenance(
            provider = event.ocr?.provider,
            model = event.ocr?.model,
            pages = event.ocr?.pages,
            confidence = event.ocr?.confidence,
            source = if (event.text?.isNotBlank() == true) OcrTextProvider.SOURCE_EVENT else OcrTextProvider.SOURCE_NONE
        )
        return objectMapper.writeValueAsString(p)
    }

    private fun parse(payload: String): Parsed<OcrCompletedEvent> = try {
        val e = objectMapper.readValue(payload, OcrCompletedEvent::class.java)
        when {
            e.eventId.isBlank() || e.tenantId.isBlank() ||
                e.firmId.isBlank() || e.documentId.isBlank() ->
                Parsed.Malformed(MalformedPayloadService.Reason.MISSING_REQUIRED_KEYS)
            else -> Parsed.Ok(e)
        }
    } catch (e: Exception) {
        Parsed.Malformed(MalformedPayloadService.Reason.PARSE_FAILED)
    }
}
