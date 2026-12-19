package com.nexora.capture.event

/**
 * The `OCR_COMPLETED` topic name — the single source of truth for both sides.
 *
 * Consumers ([com.nexora.capture.OcrMetadataExtractionService],
 * [com.nexora.capture.ClassificationMatchingService]) keep their own
 * `OCR_COMPLETED_TOPIC` constants for the `@KafkaListener` annotation (it
 * must be a compile-time constant on the listener class); they hold the same
 * value as this one. The PUBLISER ([com.nexora.capture.OcrCompletedPublisher])
 * is a plain service bean and publishes to this constant, so the wire
 * contract (topic + JSON payload) now has one owned definition instead of
 * three hard-coded copies drifting apart.
 *
 * `processingJobId` note (documented mapping, NOT a field addition): the
 * audit spec's P0-2 asks for the processing job id on the event. The
 * existing [OcrCompletedEvent] contract has no such field — its idempotency
 * key is `eventId`, and on this pipeline the processing job is literally
 * keyed by `event_id` (`tenant_common.document_processing_jobs`, one row per
 * accepted `DOCUMENT_CAPTURED` occurrence). The publisher therefore carries
 * `eventId` unchanged; a downstream consumer that needs "the job" resolves
 * it by (tenant, eventId). No contract change — the spec field maps 1:1.
 */
const val OCR_COMPLETED_TOPIC = "nexora.documents.ocr-completed"

/**
 * The `DOCUMENT_CAPTURED` topic name.
 *
 * [com.nexora.capture.DocumentCaptureProcessingService] keeps its own
 * compile-time `DOCUMENT_CAPTURED_TOPIC` constant for the `@KafkaListener`
 * annotation; this one is the owned definition the P0-1 producer side
 * (core-app's outbox dispatcher) publishes to.
 */
const val DOCUMENT_CAPTURED_TOPIC = "nexora.documents.captured"
