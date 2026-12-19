package com.nexora.capture.confidence

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.nexora.capture.ClassificationRecord

/**
 * The confidence-evaluation result (§2/§3/§6 of the confidence/review task) —
 * persisted as the `result` JSONB on `document_confidence`.
 *
 * The two confidences stay SEPARATE all the way down (§2 "Keep
 * classification confidence and client matching confidence separate. Do not
 * simply average all scores"):
 *  - [classificationConfidence] — the classifier's signal-coverage score
 *  - [clientMatchingConfidence] — the matcher's layered confidence
 * The decision is a set of per-domain GATES over those two independent
 * scores + evidence quality, never a blended number.
 */
data class ConfidenceEvaluation(
    val documentId: String,
    /** The classifier's own confidence (0..1; 0.0 when UNCLASSIFIED). */
    val classificationConfidence: Double,
    /** The matcher's own confidence (0..1; 0.0 when UNMATCHED/AMBIGUOUS). */
    val clientMatchingConfidence: Double,
    val decision: ProcessingDecision,
    /** Human-readable reasons — every decision is explainable (§3). */
    val reasons: List<String>,
    /** The evidence the gates actually looked at (explainability). */
    val evidence: Evidence
) {
    /** The §6 "confidenceEvaluation" block. */
    data class Block(
        @JsonProperty("classificationConfidence") val classificationConfidence: Double,
        @JsonProperty("clientMatchingConfidence") val clientMatchingConfidence: Double,
        @JsonProperty("overallDecision") val overallDecision: String,
        @JsonProperty("reasons") val reasons: List<String>
    )
}

/**
 * The raw evidence the gates consulted — persisted alongside the decision so
 * a reviewer can see WHY without re-running anything.
 */
data class Evidence(
    val classificationStatus: String,
    val matchingStatus: String,
    /** The OCR engine's own text confidence, when the metadata row recorded it. */
    val ocrQuality: Double?,
    /** Fraction of the key metadata fields that were actually extracted. */
    val metadataCompleteness: Double,
    val metadataFlags: List<String>,
    val metadataAvailable: Boolean
)

/**
 * The §6 "review" block — the state the document enters in the Review Queue
 * as a direct consequence of this evaluation.
 */
data class ReviewBlock(
    @JsonProperty("status") val status: String,
    @JsonProperty("suggestedClientId") val suggestedClientId: String?,
    @JsonProperty("assignedClientId") val assignedClientId: String? = null
)

/**
 * The full structured result persisted on `document_confidence.result` — the
 * §6 "Suggested response" shape, adapted to this module's conventions:
 *
 *  { documentId,
 *    confidenceEvaluation { classificationConfidence, clientMatchingConfidence,
 *                            overallDecision, reasons },
 *    evidence { ... },
 *    review { status, suggestedClientId, assignedClientId } }
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ConfidenceRecord(
    @JsonProperty("documentId") val documentId: String,
    @JsonProperty("confidenceEvaluation") val confidenceEvaluation: ConfidenceEvaluation.Block,
    @JsonProperty("evidence") val evidence: Evidence,
    @JsonProperty("review") val review: ReviewBlock,
    /** The upstream combined classification + matching result, for provenance. */
    @JsonProperty("upstream") val upstream: ClassificationRecord?
)
