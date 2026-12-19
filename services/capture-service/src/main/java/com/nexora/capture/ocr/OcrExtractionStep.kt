package com.nexora.capture.ocr

import com.nexora.capture.config.OcrProperties
import com.nexora.capture.store.ExtractionResultStore
import com.nexora.capture.store.ProcessingJob
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * The OCR step of the pipeline: run the hybrid extractor over the fetched
 * + verified bytes, then persist the structured result.
 *
 * Failure classification (mirrors the pipeline's terminal/retryable split,
 * §4 "page-level retry" + §6 "idempotency"):
 *  - [Outcome.Unavailable]     — the toolchain is absent (no python/venv)
 *    OR a transient engine error: RETRYABLE (re-queue the job).
 *  - [Outcome.Stored]          — a result (SUCCESS/PARTIAL/FAILED of a valid
 *    document) was written; the job is complete.
 *  - [Outcome.Terminal]       — a condition that will not improve on retry
 *    (e.g. a corrupt/unreadable document): the job goes terminal FAILED.
 */
@Service
class OcrExtractionStep(
    private val ocrClient: OcrClient,
    private val store: ExtractionResultStore,
    private val props: OcrProperties
) {
    private val log = LoggerFactory.getLogger(OcrExtractionStep::class.java)

    sealed interface Outcome {
        /** Nothing to do: OCR disabled — the job stays on the retrieval
         *  contract and no extraction row is written. */
        object Skipped : Outcome
        /**
         * The structured result was persisted; the job is done.
         *
         * [storedResultId] is the `extraction_results` row id this occurrence
         * actually wrote — `null` when the (tenant, event) was ALREADY stored
         * (duplicate no-op, nothing to announce). The pipeline hands it to
         * the P0-2 publisher, which skips the event on null (no duplicate
         * `OCR_COMPLETED` for a re-processed job).
         */
        data class Stored(
            val result: ExtractionResultStore.OcrExtractionRecord,
            val storedResultId: String? = null
        ) : Outcome
        /** Toolchain transiently unavailable — re-queue. */
        object Unavailable : Outcome
        /** The document cannot be extracted (corrupt / unsupported). */
        data class Terminal(val reason: String) : Outcome
    }

    /**
     * The persisted extraction record for [eventId] (any status — SUCCESS,
     * PARTIAL, or FAILED), or null when none was stored. Exposed so the
     * pipeline can carry a terminal FAILED result's residual provenance
     * (pages / partial text) into the text-less `OCR_COMPLETED` announcement:
     * a FAILED engine result may still have extracted some pages, and the
     * downstream classifier should see that text rather than nothing.
     */
    fun recordForEvent(eventId: String): ExtractionResultStore.OcrExtractionRecord? =
        store.byEvent(eventId)?.toRecord()

    fun run(job: ProcessingJob, fileName: String, bytes: ByteArray): Outcome {
        if (!props.enabled) return Outcome.Skipped

        // Idempotency (§5 "prevent duplicate processing"): a re-delivered
        // job that already produced a result must not re-run OCR.
        if (store.existsForEvent(job.eventId)) {
            val existing = store.byEvent(job.eventId)
            if (existing != null) {
                log.debug("OCR skipped for {}: result already stored (idempotent)", job.eventId)
                // Hand the EXISTING row's id back: the completion event is
                // still owed (a publish that failed on the first pass heals
                // on this re-drive) and the consumers are idempotent, so a
                // re-announcement is a refresh, never a duplicate result.
                return Outcome.Stored(existing.toRecord(), existing.id)
            }
            // The row exists but is unreadable (should not happen under the
            // same tenant; a foreign-tenant read fails closed → treat the
            // extraction as not yet done and let the unique-index backstop
            // make a second store a no-op).
        }

        val outcome = ocrClient.extract(job.documentId, fileName, bytes)
        if (outcome == null) {
            log.warn("OCR toolchain unavailable for {} — retryable", job.eventId)
            return Outcome.Unavailable
        }

        val rec = outcome.output.toRecord(job.documentId)
        // `null` = the UNIQUE index reported a duplicate (already stored by
        // an earlier occurrence) — the pipeline still completes the job, but
        // the P0-2 publisher skips it (no duplicate OCR_COMPLETED event).
        val storedResultId = store.store(job.eventId, rec)
        if (storedResultId != null) log.debug("OCR result stored for {} ({})", job.eventId, rec.status)

        // A FAILED extraction of a *valid* document (e.g. an un-OCR-able
        // binary) is terminal: re-queueing will just fail identically. A
        // PARTIAL/SUCCESS result completes the job.
        return when (outcome.output.status) {
            "FAILED" -> Outcome.Terminal(
                "OCR_FAILED: ${outcome.output.errors?.take(200) ?: "extraction produced no text"}"
            )
            else -> Outcome.Stored(rec, storedResultId)
        }
    }

    private fun ExtractionResultStore.ExtractionRow.toRecord() = ExtractionResultStore.OcrExtractionRecord(
        documentId = documentId, status = status, fileType = fileType,
        totalPages = totalPages, failedPages = failedPages, fallbackPages = fallbackPages,
        avgConfidence = avgConfidence, pagesJson = pagesJson, combinedText = combinedText,
        methodCountsJson = methodCountsJson, elapsedMs = elapsedMs, lastError = lastError
    )

    private fun OcrClient.OcrOutput.toRecord(documentId: String) = ExtractionResultStore.OcrExtractionRecord(
        documentId = documentId,
        status = status,
        fileType = fileType,
        totalPages = totalPages,
        failedPages = failedPages,
        fallbackPages = fallbackPages,
        avgConfidence = avgConfidence,
        pagesJson = pagesJson,
        combinedText = combinedText,
        methodCountsJson = methodCountsJson,
        elapsedMs = elapsedMs,
        lastError = errors
    )
}
