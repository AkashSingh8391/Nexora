package com.nexora.capture.domain

/**
 * Processing-job lifecycle.
 *
 *   QUEUED     — captured event accepted, waiting for a worker.
 *   PROCESSING — a worker has claimed the job and is fetching/validating.
 *   PROCESSED  — retrieval + validation + integrity check succeeded.
 *   FAILED     — terminal: either a terminal failure (document not found /
 *                 not owned by this firm / invalid) or a retryable failure
 *                 that exhausted [DocumentProcessingProperties.maxRetries].
 *
 * A FAILED job that hit the terminal (non-retryable) conditions stays FAILED
 * with no further retry; the terminal reason is recorded in
 * [com.nexora.capture.store.ProcessingJob.lastError].
 */
enum class ProcessingStatus {
    QUEUED,
    PROCESSING,
    PROCESSED,
    FAILED
}
