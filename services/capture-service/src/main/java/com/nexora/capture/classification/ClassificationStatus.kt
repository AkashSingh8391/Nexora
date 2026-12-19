package com.nexora.capture.classification

/**
 * Outcome of the classification stage (§5 of the classification/matching task).
 *
 * These are processing statuses for the pipeline — NOT the V28 document-
 * lifecycle statuses on `files` (§9: those are never touched).
 *
 *  - [CLASSIFIED]   — a specific [DocumentType] was identified with
 *    confidence ≥ the documented threshold AND that type's signals came from
 *    the document's own text/metadata (never the filename alone, §6).
 *  - [UNCLASSIFIED] — no type had enough textual evidence, the best types
 *    tied, or the winning type was below the threshold. Reasons are stored
 *    (§6 "Store reasons for classification decisions"); the document is NOT
 *    forced into a category.
 */
enum class ClassificationStatus {
    CLASSIFIED,
    UNCLASSIFIED
}
