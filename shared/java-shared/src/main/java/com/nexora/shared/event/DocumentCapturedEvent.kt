package com.nexora.shared.event

import java.time.Instant

/**
 * The `DOCUMENT_CAPTURED` Kafka wire contract (JSON string payload on
 * `nexora.documents.captured`) — the shared producer/consumer event type,
 * canonical home in java-shared so the producer (core-app's capture outbox
 * dispatcher) and the consumer (capture-service's processing pipeline)
 * serialize the SAME class.
 *
 *  - `eventId` is the duplicate-prevention key: the same capture occurrence
 *    is always published under one stable eventId (generated once per
 *    PENDING→CAPTURED transition on the producer side), and the worker
 *    enforces exactly-once job creation on it (UNIQUE (tenant, event)).
 *  - `tenantId`/`firmId` are carried for routing only — NEVER trusted for
 *    authorisation. They come from the producer's server-side context
 *    (TenantContext + the caller-verified capture row), never from client
 *    input. The processor re-verifies ownership by re-reading the document
 *    row scoped to (tenantId, firmId); a cross-tenant event fails closed.
 *  - P0-1 storage/content descriptor fields (`storageKey`, `contentType`,
 *    `fileSize`, `capturedAt`): the capture-time object descriptor so
 *    downstream tooling can describe the object without a Wasabi round-trip.
 *    All OPTIONAL (default null) — the consumer's pipeline contract
 *    (fetch → verify sha256 → process) is unchanged by their presence.
 *
 * The producer serialises this exact shape; the consumer parses it with a
 * default-tolerant ObjectMapper (absent optional fields → null).
 */
data class DocumentCapturedEvent(
    val eventId: String,
    val eventType: String? = null,
    val tenantId: String,
    val firmId: String,
    val documentId: String,
    val clientFileId: String? = null,
    val sha256: String? = null,
    val occurredAt: Instant? = null,
    val storageKey: String? = null,
    val contentType: String? = null,
    val fileSize: Long? = null,
    val capturedAt: Instant? = null
) {
    companion object {
        const val EVENT_TYPE = "DOCUMENT_CAPTURED"
        /** The Kafka topic this event is published to / consumed from. */
        const val TOPIC = "nexora.documents.captured"
    }
}
