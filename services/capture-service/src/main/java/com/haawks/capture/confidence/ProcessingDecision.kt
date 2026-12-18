package com.haawks.capture.confidence

/**
 * The next-processing decision the confidence-evaluation stage produces
 * (§3 of the confidence/review task).
 *
 * These are PROPOSED processing decisions for the pipeline — they are
 * persisted on `document_classification.decision` / the review-queue row and
 * are NOT V28 document-lifecycle statuses (`files.status` keeps its own
 * REQUESTED/RECEIVED/SIGNED/LOCKED/PAID/ARCHIVED vocabulary, §9).
 *
 *  - [AUTO_PROCESS]        — both halves clear every gate; no human needed.
 *  - [REVIEW_REQUIRED]    — a gate failed on evidence quality/consistency;
 *                            staff confirms before processing.
 *  - [UNMATCHED]          — no reliable client match; staff assigns a client.
 *  - [AMBIGUOUS]          — several clients are viable; staff picks.
 *  - [PROCESSING_FAILED]  — a required upstream result is missing/failed;
 *                            staff investigates.
 *
 * A non-AUTO decision is what lands the document in the Review Queue (§4).
 */
enum class ProcessingDecision {
    AUTO_PROCESS,
    REVIEW_REQUIRED,
    UNMATCHED,
    AMBIGUOUS,
    PROCESSING_FAILED
}
