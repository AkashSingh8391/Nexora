package com.haawks.capture.event

import java.time.Instant

/**
 * The `OCR_COMPLETED` Kafka event contract (JSON string payload on
 * `haawks.documents.ocr-completed`) — the integration surface with the OCR /
 * text-extraction stage. **The OCR engine itself does not exist yet** (see
 * `docs/OCR-INTEGRATION-CONTRACT.md`); this data class defines the wire
 * shape the future provider publishes against.
 *
 *  - `text` is the full extracted text (pages joined with `\n`). It MAY be
 *    absent: non-text MIME types wait for a real OCR pass, and the service
 *    parks the metadata row as PENDING instead of failing.
 *  - `tenantId`/`firmId` are carried for routing only — NEVER trusted. The
 *    consumer re-verifies document ownership by reading
 *    `tenant_common.files` scoped to (tenantId, firmId); a mismatch or
 *    missing row fails closed.
 *  - `eventId` is the idempotency key for the OCR occurrence: a replayed
 *    event reprocesses the same document+version and refreshes the single
 *    metadata row (latest-wins) rather than duplicating it.
 *  - `ocr` is optional provenance (engine/model/pages/confidence) stored
 *    alongside the result for later confidence evaluation.
 *  - P0-2 producer extension (compatible, additive-only): `extractionResultId`
 *    (the `tenant_common.extraction_results` row id this event was published
 *    for — null on hand-built events) and `extractionStatus` (SUCCESS /
 *    PARTIAL of the persisted result; the publisher NEVER emits FAILED).
 *    Both default to null, so existing payloads (hand-published in tests or
 *    replayed from before the extension) still parse; consumers that only
 *    read `text` / `ocr` / `eventId` are unaffected. No topic or field was
 *    renamed — the wire contract is unchanged.
 */
data class OcrCompletedEvent(
    val eventId: String,
    val eventType: String? = null,
    val tenantId: String,
    val firmId: String,
    val documentId: String,
    val version: Int = 1,
    val clientFileId: String? = null,
    val sha256: String? = null,
    val text: String? = null,
    val ocr: OcrProvenance? = null,
    val occurredAt: Instant? = null,
    val extractionResultId: String? = null,
    val extractionStatus: String? = null
) {
    companion object {
        const val EVENT_TYPE = "OCR_COMPLETED"
    }
}

/** Provenance of the text: which engine produced it (optional). */
data class OcrProvenance(
    val provider: String? = null,
    val model: String? = null,
    val pages: Int? = null,
    val confidence: Double? = null
)
