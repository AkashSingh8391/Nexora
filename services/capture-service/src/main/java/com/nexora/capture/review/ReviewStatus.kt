package com.nexora.capture.review

/**
 * The review-workflow states for `document_review_queue` items (§4 of the
 * confidence/review task).
 *
 * These are PROPOSED review workflow states — they live on the review-queue
 * table, NOT on the V28 document lifecycle (`files.status` keeps its own
 * REQUESTED/RECEIVED/SIGNED/LOCKED/PAID/ARCHIVED, §9).
 *
 *  - [PENDING]     — enqueued by the confidence stage, awaiting a reviewer.
 *  - [IN_REVIEW]   — a reviewer has claimed it.
 *  - [APPROVED]    — a reviewer accepted the document as-is.
 *  - [CORRECTED]   — a reviewer fixed the classification and/or the client
 *                    assignment (the correction is recorded).
 *  - [REJECTED]    — a reviewer rejected the document (it is not a valid
 *                    record for this client/category).
 *
 * [OPEN] items (PENDING + IN_REVIEW) are the pipeline's upsert target: a
 * re-processed event refreshes the snapshot. A [DECIDED] item
 * (APPROVED/CORRECTED/REJECTED) is a human decision and is NEVER re-opened
 * by the pipeline.
 */
enum class ReviewStatus {
    PENDING, IN_REVIEW, APPROVED, CORRECTED, REJECTED;

    val isOpen: Boolean get() = this == PENDING || this == IN_REVIEW
    val isDecided: Boolean get() = this == APPROVED || this == CORRECTED || this == REJECTED
}
