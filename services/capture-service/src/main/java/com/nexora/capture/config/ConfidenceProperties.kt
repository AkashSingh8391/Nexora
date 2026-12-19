package com.nexora.capture.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Confidence-evaluation tunables (`nexora.capture.confidence.*`).
 *
 * The task spec says: "Do not invent fixed confidence thresholds. Make
 * thresholds configurable and document the initial implementation defaults."
 * The documented defaults live HERE, in one place; every decision that
 * consults them stores its reason (§3 "explainable evaluation").
 *
 * The two confidence tracks stay SEPARATE — there is deliberately no single
 * blended "overall confidence"; the decision is a set of independent gates
 * (see [com.nexora.capture.confidence.ConfidenceEvaluator]):
 *
 *  - [autoClassifyFloor] — a document AUTO-PROCESSES only when the
 *    classifier's confidence reaches this floor (in the all-gates posture
 *    below the auto-match floor). Default 0.50: the
 *    classifier already refuses to CLASSIFY below 0.5 (ClassificationProperties);
 *    a determinate type at 0.50 or above may pass this gate, while the
 *    independent client/OCR/metadata gates can still require human review.
 *  - [autoMatchFloor] — the client match must reach this confidence to
 *    auto-process. Default 0.90. The match-dominant auto-file rule
 *    (owner-approved): a SINGLE resolved client (matcher status MATCHED,
 *    or the owner-anchored REVIEW_REQUIRED) at/above this floor AUTO-FILES
 *    on its own — the document is placed in that client's folder — and the
 *    classification / OCR-quality / metadata-completeness gates become
 *    ADVISORY: their failures no longer veto the client decision, they
 *    only decide placement depth (the FY/category template when the
 *    metadata is complete, else the client-file root). Below the floor —
 *    and for AMBIGUOUS / UNMATCHED matches — the classic all-gates
 *    posture stands. Mis-assigning a document to the wrong client is the
 *    costliest error in the pipeline, so only near-certain single-client
 *    matches auto-file; everything else is REVIEW_REQUIRED.
 *  - [ocrQualityFloor] — the OCR engine's own text confidence (recorded in
 *    the metadata provenance) must reach this floor. Default 0.70: below
 *    it the extracted evidence is suspect regardless of downstream scores.
 *    Skipped when the engine recorded no confidence (no evidence → no penalty).
 *  - [metadataCompletenessFloor] — the fraction of the key metadata fields
 *    (names, registration/reference numbers, postcode, email, document date)
 *    that must be present for automation. Default 0.50.
 */
@ConfigurationProperties(prefix = "nexora.capture.confidence")
data class ConfidenceProperties(
    val autoClassifyFloor: Double = 0.50,
    val autoMatchFloor: Double = 0.90,
    val ocrQualityFloor: Double = 0.70,
    val metadataCompletenessFloor: Double = 0.50
)
