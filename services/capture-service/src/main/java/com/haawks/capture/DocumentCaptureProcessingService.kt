package com.haawks.capture

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.event.DocumentCapturedEvent
import com.haawks.capture.ocr.OcrExtractionStep
import com.haawks.capture.store.ProcessingJob
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.capture.storage.DocumentFetchException
import com.haawks.capture.storage.DocumentStorage
import com.haawks.capture.storage.DocumentTooLargeException
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.handler.annotation.Header
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.Instant

/**
 * The `DOCUMENT_CAPTURED` Kafka consumer + background-processing worker.
 *
 * Pipeline per event:
 *   1. Parse the JSON payload into [DocumentCapturedEvent]. A structurally
 *      malformed payload is a terminal no-op (log + skip; there is no job to
 *      retry).
 *   2. [ProcessingJobStore.insertIfAbsent] — duplicate prevention: a replayed
 *      or concurrently-published event for the same (tenant, eventId) hits
 *      the UNIQUE index and is reported as [ProcessingJobStore.AcceptOutcome.Duplicate].
 *   3. [ProcessingJobStore.claimJob] — the QUEUED→PROCESSING flip. Two
 *      workers racing on the same event serialize here; only the winner
 *      (non-null) proceeds.
 *   4. [processJob] — fetch from Wasabi, validate ownership (scoped
 *      `tenant_common.files` lookup), cross-check sha256, mark PROCESSED —
 *      or classify the failure as terminal vs retryable and requeue / fail.
 *
 * [TenantContext] is bound for the duration of each job (keying the store's
 * scoped SQL + the RLS GUC) and always cleared afterwards (listener threads
 * are pooled and reused).
 *
 * This class is the only one that knows Kafka — the processing logic is a
 * plain Spring bean, so a scheduled drain, an ops re-drive endpoint, or a
 * test can reach [handle] without a broker.
 */
@Service
class DocumentCaptureProcessingService(
    private val store: ProcessingJobStore,
    private val storage: DocumentStorage,
    private val props: DocumentProcessingProperties,
    private val objectMapper: ObjectMapper,
    private val ocr: OcrExtractionStep,
    private val ocrCompleted: OcrCompletedPublisher,
    private val malformed: MalformedPayloadService
) {
    private val log = LoggerFactory.getLogger(DocumentCaptureProcessingService::class.java)

    companion object {
        /** The topic this consumer listens on. */
        const val DOCUMENT_CAPTURED_TOPIC = "haawks.documents.captured"

        /** F-4: required wire keys — absent / null / blank ⇒
         *  [MalformedPayloadService.Reason.MISSING_REQUIRED_KEYS]. The shared
         *  [DocumentCapturedEvent] deserialiser makes these non-nullable, so
         *  a missing key cannot reach [Parsed.Ok] through Jackson alone. */
        val REQUIRED_KEYS = listOf("eventId", "tenantId", "firmId", "documentId")
    }

    @KafkaListener(topics = [DOCUMENT_CAPTURED_TOPIC], groupId = "capture-service" + "\${HAAWKS_CAPTURE_GROUP_SUFFIX:}")
    fun onDocumentCaptured(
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
     * Event → (dedup-insert) → claim → process. Also the entry point the
     * scheduled drain / ops re-drive / tests use (no Kafka required).
     *
     * Returns true when a NEW job was created and processed this call, false
     * when the event was a duplicate (already accepted).
     */
    fun handle(event: DocumentCapturedEvent): Boolean {
        TenantContext.set(event.tenantId, event.firmId)
        try {
            return when (val outcome = store.insertIfAbsent(
                eventId = event.eventId,
                tenantId = event.tenantId,
                firmId = event.firmId,
                documentId = event.documentId,
                clientFileId = event.clientFileId,
                enqueuedAt = event.occurredAt ?: Instant.now(),
                expectedSha256 = event.sha256
            )) {
                is ProcessingJobStore.AcceptOutcome.Duplicate -> {
                    log.debug("capture: duplicate event {} skipped", event.eventId)
                    false
                }
                is ProcessingJobStore.AcceptOutcome.Inserted -> {
                    // Freshly accepted: claim it (QUEUED→PROCESSING) and process.
                    val claimed = store.claimJob(event.eventId)
                    if (claimed != null) processJob(claimed)
                    true
                }
            }
        } finally {
            TenantContext.clear()
        }
    }

    /**
     * Core: fetch → validate ownership → integrity-check → PROCESSED, or
     * classify the failure and re-queue / fail. Must be called under a
     * [TenantContext] bound to [job.tenantId] (the store enforces this).
     */
    fun processJob(job: ProcessingJob) {
        TenantContext.set(job.tenantId, job.firmId)
        try {
            // 1) Ownership + accessibility: the document must exist in this
            //    tenant AND this firm (scoped WHERE; RLS on Postgres too).
            val doc = store.findDocument(job.documentId, job.firmId)
            if (doc == null) {
                store.markFailed(job.eventId, "DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM", job.retries)
                terminalAttempt(job, "DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM")
                log.warn(
                    "capture: {} terminal — document {} not found / not owned by firm {}",
                    job.eventId, job.documentId, job.firmId
                )
                return
            }

            // 2) Retrieval from Wasabi (transient errors are retryable).
            val bytes = try {
                storage.fetch(doc.storageKey)
            } catch (e: DocumentTooLargeException) {
                store.markFailed(job.eventId, "DOCUMENT_TOO_LARGE", job.retries)
                terminalAttempt(job, "DOCUMENT_TOO_LARGE: ${e.message}")
                log.error("capture: {} terminal — {}", job.eventId, e.message)
                return
            } catch (e: DocumentFetchException) {
                onRetryableFailure(job, "STORAGE_FETCH_FAILED", e)
                return
            }
            if (bytes == null) {
                store.markFailed(job.eventId, "DOCUMENT_MISSING_IN_STORAGE", job.retries)
                terminalAttempt(job, "DOCUMENT_MISSING_IN_STORAGE: object ${doc.storageKey} missing in Wasabi")
                log.warn(
                    "capture: {} terminal — object {} missing in Wasabi",
                    job.eventId, doc.storageKey
                )
                return
            }

            // 3) Integrity: when the row recorded a capture-time sha256,
            //    cross-check the fetched bytes against it.
            val computedSha = sha256Hex(bytes)
            val expectedSha = job.expectedSha256
            if (expectedSha != null && expectedSha.isNotBlank() &&
                !expectedSha.equals(computedSha, ignoreCase = true)
            ) {
                store.markFailed(job.eventId, "SHA256_MISMATCH", job.retries)
                terminalAttempt(job, "SHA256_MISMATCH")
                log.error(
                    "capture: {} terminal — sha256 mismatch (expected {}, got {})",
                    job.eventId, expectedSha, computedSha
                )
                return
            }

            // 4) OCR step (§Sprint-4): when enabled, run the hybrid
            //    extractor over the verified bytes and persist the
            //    structured result. When disabled, `ocr` returns Skipped and
            //    the job stays on the retrieval+verification contract.
            val fileName = doc.fileName.ifBlank { doc.storageKey.substringAfterLast('/') }
            when (val ocrOutcome = ocr.run(job, fileName, bytes)) {
                is OcrExtractionStep.Outcome.Skipped -> {
                    // OCR lane disabled: the retrieval + verification contract
                    // is met, but the document has NO usable text, so it
                    // cannot be auto-classified. Announce it text-less so the
                    // downstream chain (metadata → classification → confidence
                    // → review-queue) routes it to a human in the Staff Review
                    // Queue instead of silently stranding it in the General
                    // Inbox. This is the recovery for documents captured while
                    // OCR was off (a PROCESSED job with no extraction result).
                    // No OCR confidence / matching floor is touched.
                    ocrCompleted.publishUnreadable(job, null, "OCR_DISABLED")
                }
                is OcrExtractionStep.Outcome.Stored -> {
                    // P0-2: the result is PERSISTED (the store already
                    // committed it, inside this job's tenant context) —
                    // now announce it. `storedResultId` null = duplicate
                    // no-op (no re-announcement); a FAILED status is
                    // filtered inside the publisher. Soft-fail: a Kafka
                    // error never fails the job (the DB row stands).
                    ocrCompleted.publish(job, ocrOutcome.result, ocrOutcome.storedResultId)
                }
                is OcrExtractionStep.Outcome.Unavailable -> {
                    // Transient toolchain outage: treat like a retryable
                    // processing failure (re-queue) — NOT terminal.
                    onRetryableFailure(job, "OCR_UNAVAILABLE", RuntimeException(ocrOutcome::class.java.name))
                    // When this call EXHAUSTS the retry budget the job just
                    // went terminal FAILED and the document will never be
                    // OCR'd: announce it text-less (like a terminal OCR
                    // failure) so the review-queue lane surfaces it with the
                    // OCR_UNAVAILABLE reason right away — the stranded-drain
                    // is the belt, this is the suspenders.
                    if (job.retries + 1 > props.maxRetries) {
                        ocrCompleted.publishUnreadable(job, null, "OCR_UNAVAILABLE")
                    }
                    return
                }
                is OcrExtractionStep.Outcome.Terminal -> {
                    store.markFailed(job.eventId, ocrOutcome.reason, job.retries)
                    terminalAttempt(job, "OCR_TERMINAL: ${ocrOutcome.reason}")
                    log.warn("capture: {} terminal — {}", job.eventId, ocrOutcome.reason)
                    // The OCR engine terminally failed (unsupported type /
                    // corrupt / no text). The document WAS retrieved +
                    // verified but produced no usable text: announce it so
                    // downstream routes it to the Staff Review Queue with the
                    // failure reason visible — a clear, retryable error
                    // instead of a silent strand in the General Inbox. The
                    // job stays terminal-FAILED (the OCR audit trail); the
                    // announcement drives the document-level pipeline. Carry
                    // the persisted FAILED record (if any) so a PARTIAL
                    // text / page provenance still reaches the classifier;
                    // `publishUnreadable` is idempotent on the event id, so
                    // a re-drive replays it without duplicating.
                    val failedRecord = ocr.recordForEvent(job.eventId)
                    ocrCompleted.publishUnreadable(job, failedRecord, "OCR_FAILED: ${ocrOutcome.reason}")
                    return
                }
            }

            // 5) Success: PROCESSED, record the verified hash (preserve the
            //    accumulated retry count from the re-queue attempts).
            store.markProcessed(job.eventId, computedSha, job.retries)
            store.recordAttempt(
                job.eventId, store.nextAttemptNumber(job.eventId),
                "PROCESSED", "OK (${bytes.size} bytes, sha256=${computedSha.take(16)}…)"
            )
            log.info("capture: {} PROCESSED ({} bytes, sha256={})", job.eventId, bytes.size, computedSha)
        } catch (e: Exception) {
            onRetryableFailure(job, "PROCESSING_FAILED", e)
        } finally {
            TenantContext.clear()
        }
    }

    /**
     * Terminal-vs-retryable decision for the automatic retry path: re-queue
     * (incrementing `retries`) until [DocumentProcessingProperties.maxRetries]
     * is reached, then mark terminal FAILED.
     *
     * V9 delayed retry: a re-queued job is NOT immediately claimable — its
     * `next_retry_at` is stamped with a growing backoff
     * ([DocumentProcessingProperties.retryDelayMillis] base +
     * [DocumentProcessingProperties.failureBackoffMillis] per already-failed
     * attempt), so a transient Wasabi/DB outage is retried on a pause, not a
     * hot spin. The claim paths (Kafka-driven claim, drain, `claimNextQueuedJob`)
     * all gate on `next_retry_at <= now()`; a permanent failure still fails
     * terminal on the next failure, immediately (no backoff applies once the
     * retry budget is exhausted). Every attempt (retry, processed, failed)
     * appends an ordered row to `document_processing_job_attempts` — the job
     * counters stay the quick state, the table is the audit history.
     */
    /** Append a terminal (non-retried) attempt row — the audit trail for the
     *  "why did this job stop here" question the `last_error` string alone
     *  only answers on the job's final state. */
    private fun terminalAttempt(job: ProcessingJob, detail: String) {
        store.recordAttempt(job.eventId, store.nextAttemptNumber(job.eventId), "FAILED", detail)
    }

    private fun onRetryableFailure(job: ProcessingJob, reason: String, cause: Throwable) {
        val detail = "$reason: ${cause.message?.take(200)}"
        val nextRetries = job.retries + 1
        if (nextRetries > props.maxRetries) {
            store.markFailed(job.eventId, "$reason: max retries (${props.maxRetries}) exhausted", job.retries)
            store.recordAttempt(job.eventId, store.nextAttemptNumber(job.eventId), "FAILED", detail)
            log.error(
                "capture: {} FAILED — {} (gave up after {} retries)",
                job.eventId, reason, props.maxRetries, cause
            )
        } else {
            val backoffMs = props.retryDelayMillis + props.failureBackoffMillis * nextRetries
            val nextRetryAt = Instant.now().plus(backoffMs, java.time.temporal.ChronoUnit.MILLIS)
            store.requeueForRetry(job.eventId, nextRetries, detail, nextRetryAt)
            store.recordAttempt(job.eventId, store.nextAttemptNumber(job.eventId), "RETRY", detail)
            log.warn(
                "capture: {} retryable {} — requeued (retry {}/{}, eligible at {})",
                job.eventId, reason, nextRetries, props.maxRetries, nextRetryAt, cause
            )
        }
    }

    /**
     * F-4: structure-check the payload BEFORE Jackson's deserialiser, so the
     * DLQ label is precise:
     *  - not parseable as JSON → [MalformedPayloadService.Reason.PARSE_FAILED]
     *  - a JSON object with a required key (eventId / tenantId / firmId /
     *    documentId) absent, null or blank →
     *    [MalformedPayloadService.Reason.MISSING_REQUIRED_KEYS].
     *
     * Pre-fix both collapsed to PARSE_FAILED: a missing non-nullable key
     * throws inside `readValue` (observed live in the 2026-12-08 run as the
     * T6b deviation — `{"eventType":"DOCUMENT_CAPTURED"}` labelled
     * `parse_failed`). Structurally-OK JSON that still deserialises to a
     * non-usable event (wrong-shaped optional field…) remains PARSE_FAILED.
     */
    private fun parse(payload: String): Parsed<DocumentCapturedEvent> {
        val tree = try {
            objectMapper.readTree(payload)
        } catch (e: Exception) {
            return Parsed.Malformed(MalformedPayloadService.Reason.PARSE_FAILED)
        }
        if (!tree.isObject) {
            // Not a JSON object at all (literal null / array / number) — the
            // event shape is always a JSON object.
            return Parsed.Malformed(MalformedPayloadService.Reason.PARSE_FAILED)
        }
        if (REQUIRED_KEYS.any { !hasUsableValue(tree, it) }) {
            return Parsed.Malformed(MalformedPayloadService.Reason.MISSING_REQUIRED_KEYS)
        }
        return runCatching {
            Parsed.Ok(objectMapper.treeToValue(tree, DocumentCapturedEvent::class.java)!!)
        }.getOrElse {
            Parsed.Malformed(MalformedPayloadService.Reason.PARSE_FAILED)
        }
    }

    /** A required key is usable when present, non-null, and non-blank text. */
    private fun hasUsableValue(tree: JsonNode, key: String): Boolean {
        val node = tree.get(key) ?: return false
        return !node.isNull && node.asText().isNotBlank()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
