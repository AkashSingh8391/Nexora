package com.haawks.capture.matching

import com.haawks.capture.classification.DocumentTypeClassifier.ClassificationResult

/**
 * The client-matching half of the combined result (§5 of the
 * classification/matching task).
 *
 *  - [status] — [ClientMatchingStatus] (MATCHED / UNMATCHED / AMBIGUOUS /
 *    REVIEW_REQUIRED).
 *  - [candidate] — set ONLY for MATCHED / REVIEW_REQUIRED (the single best
 *    candidate). For AMBIGUOUS it is `null`; the [candidates] list holds
 *    every viable client so the review stage can pick (the matcher never
 *    arbitrates, §4).
 *  - [matchedFields] — the named entity types that contributed (e.g.
 *    "companyName", "companyRegistrationNumber", "postcode").
 *  - [confidence] — DETERMINISTIC, no invented probability:
 *      1.0   strong exact evidence (exact name / registration / reference /
 *            an owning-client-file link)
 *      0.9   a normalized (spelling-variant) name match
 *      0.5–1 the layered composite score (postcode + name similarity + …)
 *      0.0   no evidence
 *    The status floors (what score promotes COMPOSITE to MATCHED vs
 *    REVIEW_REQUIRED vs UNMATCHED) are configurable and documented in
 *    [com.haawks.capture.config.ClientMatchingProperties] (§4 "keep
 *    thresholds configurable and document the chosen defaults").
 */
data class ClientMatchResult(
    val status: ClientMatchingStatus,
    /** The winning client, when MATCHED or REVIEW_REQUIRED (the sole candidate). */
    val candidate: ClientRecord? = null,
    /** Every viable candidate, when AMBIGUOUS (review picks among these). */
    val candidates: List<ClientRecord> = emptyList(),
    val matchedFields: List<String> = emptyList(),
    val confidence: Double = 0.0,
    val reasons: List<String> = emptyList()
)

/**
 * The combined classification + matching result (§5 "Combined Processing
 * Output"), persisted as JSONB on `document_classification` and fed to the
 * downstream stages (review queue / filing — out of scope here, §9).
 */
data class ClassificationAndMatchingResult(
    val classification: ClassificationResult,
    val matching: ClientMatchResult
)
