package com.nexora.core.dto

/**
 * Read-only projection of the OCR pipeline state for one document — the
 * "accessibility consumer" surface the frontend polls after an upload
 * (upload → document capture → OCR → extracted text).
 *
 * The data lives in `tenant_common.extraction_results` +
 * `tenant_common.document_processing_jobs` (owned by the capture pipeline;
 * core-app reads them as the `nexora_app` role, whose RLS tenant policy
 * scopes both tables to the request's bound tenant — no cross-tenant rows
 * are ever visible, and an empty tenant GUC fails every query closed).
 *
 * [status] is a STABLE four-state machine for the UI:
 *  - PENDING     — no processing job yet (the capture event is still in the
 *                  outbox / not yet consumed by the OCR worker).
 *  - PROCESSING  — a job is queued or running (or the job finished but its
 *                  result row is not yet visible — the transient state).
 *  - COMPLETED   — an extraction result with status SUCCESS or PARTIAL.
 *  - FAILED      — terminal job failure or a FAILED extraction result.
 * The raw pipeline status values are preserved in [ocrStatus] / [lastError]
 * so the UI can surface detail without re-implementing pipeline semantics.
 */
data class OcrExtractionResponse(
    val documentId: String,
    /** The document row's current version (files.version). */
    val version: Int,
    /** PENDING | PROCESSING | COMPLETED | FAILED — see the class doc. */
    val status: String,
    /** The capture pipeline's raw extraction status (SUCCESS | PARTIAL |
     *  FAILED) when a result row exists; null while still processing. */
    val ocrStatus: String?,
    /** The pipeline's own failure text (job.last_error / result.last_error). */
    val lastError: String?,
    val totalPages: Int?,
    val failedPages: Int?,
    val avgConfidence: Double?,
    /** Engine method breakdown (e.g. {"TESSERACT": 3, "NATIVE_PDF": 7}). */
    val methodCounts: Map<String, Int>?,
    /** The combined, page-ordered extracted text (null until COMPLETED). */
    val combinedText: String?,
    /** Per-page results (page number, method, confidence, text, error). */
    val pages: List<OcrExtractionPage>?,
    /** When the extraction ran (ISO-8601; null until COMPLETED). */
    val extractedAt: String?,
    /** When the newest processing job was enqueued (ISO-8601). */
    val enqueuedAt: String?,
)

/** One OCR'd page of a document (the pipeline's per-page record). */
data class OcrExtractionPage(
    val page: Int,
    val method: String?,
    val confidence: Double?,
    val text: String?,
    val error: String?,
)
