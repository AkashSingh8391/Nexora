package com.haawks.capture.matching

/**
 * Client-matching outcome (§5 of the classification/matching task).
 * These are processing statuses for the pipeline — NOT the V28
 * document-lifecycle statuses on `files` (§9: those are never touched).
 *
 *  - [MATCHED]        — exactly one client with sufficient evidence.
 *  - [UNMATCHED]      — no existing client in the firm has matching evidence
 *                       (a new client would need to be created — OUT of scope,
 *                       §3 "Do not create new client records automatically").
 *  - [AMBIGUOUS]      — two or more clients match with similar evidence;
 *                       never an arbitrary pick, the document goes to review.
 *  - [REVIEW_REQUIRED]— a single candidate matches, but the evidence is
 *                       weak (below the documented confidence floor) or
 *                       conflicting (e.g. names agree but postcodes differ);
 *                       a human confirms before it is treated as MATCHED.
 */
enum class ClientMatchingStatus {
    MATCHED,
    UNMATCHED,
    AMBIGUOUS,
    REVIEW_REQUIRED
}
