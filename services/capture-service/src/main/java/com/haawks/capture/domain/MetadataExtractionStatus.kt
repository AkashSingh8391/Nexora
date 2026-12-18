package com.haawks.capture.domain

/**
 * Lifecycle of one metadata-extraction attempt (per document + version,
 * latest-wins on re-OCR). Distinct from the V28 document-lifecycle status on
 * `files` (REQUESTED/RECEIVED/…) — extraction state never mutates the
 * document lifecycle (§11: V28 statuses untouched).
 *
 *   PENDING   — accepted but no usable text yet (OCR not run / non-text MIME);
 *               re-drainable.
 *   EXTRACTED — deterministic extraction completed; fields may be partly null
 *               (missing is normal, not an error).
 *   FAILED    — terminal for this attempt (ownership mismatch, unreadable or
 *               oversized text, unexpected error; reason in `errors`).
 */
enum class MetadataExtractionStatus {
    PENDING,
    EXTRACTED,
    FAILED
}
