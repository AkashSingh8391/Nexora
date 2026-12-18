package com.haawks.capture.event

import java.time.Instant

/**
 * The `DOCUMENT_METADATA_EXTRACTED` Kafka event (JSON string payload on
 * `haawks.documents.metadata-extracted`) — what the classification / client
 * matching / confidence / review-queue / filing stages (§7) consume.
 *
 * Carries **pointers, not payloads**: only the handful of headline fields
 * the next stages need to start their work (client/company identity,
 * document date, registration number). The full structured metadata lives
 * in `tenant_common.document_metadata` (single source of truth) — the
 * event stays small and the DB row stays authoritative.
 *
 * Publish is toggleable (`haawks.capture.metadata-publish-enabled`) and a
 * publish failure NEVER fails the extraction (the row is already persisted;
 * a missed event is recoverable from the DB).
 */
data class MetadataExtractedEvent(
    val eventId: String,
    val eventType: String? = null,
    val tenantId: String,
    val firmId: String,
    val documentId: String,
    val version: Int = 1,
    val clientFileId: String? = null,
    val clientName: String? = null,
    val companyName: String? = null,
    val companyRegistrationNumber: String? = null,
    val documentDate: String? = null,
    /** [com.haawks.capture.domain.MetadataExtractionStatus].name of the attempt. */
    val status: String,
    val occurredAt: Instant? = null
) {
    companion object {
        const val EVENT_TYPE = "DOCUMENT_METADATA_EXTRACTED"
    }
}
