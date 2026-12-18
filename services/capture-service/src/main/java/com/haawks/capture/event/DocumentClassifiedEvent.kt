package com.haawks.capture.event

import java.time.Instant

/**
 * The `DOCUMENT_CLASSIFIED` pointer event (JSON string payload on
 * `haawks.documents.classified`) — the integration point between the
 * classification/matching stage and the confidence-evaluation / review-queue
 * stage.
 *
 * Carries **pointers, not payloads** (same convention as
 * [MetadataExtractedEvent]): the headline statuses so the next stage can
 * start, and the document/tenant/firm ids to re-read the authoritative rows
 * (`document_classification` / `document_metadata` / `files`).
 *
 * Published only when `haawks.capture.classified-publish-enabled` is on
 * (default off, like the metadata pointer publish): the DB row is the
 * source of truth and a missed event is recoverable. A publish failure
 * NEVER fails the classification (the row is already persisted).
 */
data class DocumentClassifiedEvent(
    val eventId: String,
    val eventType: String? = null,
    val tenantId: String,
    val firmId: String,
    val documentId: String,
    val version: Int = 1,
    val clientFileId: String? = null,
    /** [com.haawks.capture.classification.ClassificationStatus].name */
    val classificationStatus: String,
    /** [com.haawks.capture.matching.ClientMatchingStatus].name */
    val matchingStatus: String,
    val occurredAt: Instant? = null
) {
    companion object {
        const val EVENT_TYPE = "DOCUMENT_CLASSIFIED"
        const val TOPIC = "haawks.documents.classified"
    }
}
