package com.haawks.capture.store

import com.haawks.capture.domain.ProcessingStatus
import java.time.Instant

/**
 * A row in `tenant_common.document_processing_jobs` — one per accepted
 * `DOCUMENT_CAPTURED` occurrence, keyed for duplicate prevention by
 * (tenantId, eventId).
 *
 * [lastError] records the terminal/retryable failure reason;
 * [retries] counts how many times the job has been re-attempted since it
 * was enqueued (0 on first acceptance).
 */
data class ProcessingJob(
    val eventId: String,
    val tenantId: String,
    val firmId: String,
    val documentId: String,
    val clientFileId: String?,
    val status: ProcessingStatus,
    val retries: Int,
    val lastError: String? = null,
    val enqueuedAt: Instant?,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    /** Capture-time hash carried by the event; cross-checked after fetch. */
    val expectedSha256: String? = null,
    /** Present when the worker has validated + fetched the object. */
    val verifiedSha256: String? = null,
    /** V9 backoff: the earliest moment a re-queued (status='QUEUED') job may
     *  be claimed again. `null` = immediately eligible (fresh accept,
     *  drain crash-recovery, or a claim that cleared it). */
    val nextRetryAt: Instant? = null
)
