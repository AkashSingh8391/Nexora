package com.nexora.capture.confidence

import com.nexora.capture.classification.ClassificationStatus
import com.nexora.capture.classification.DocumentTypeClassifier.ClassificationResult
import com.nexora.capture.config.ConfidenceProperties
import com.nexora.capture.domain.DocumentMetadata
import com.nexora.capture.matching.ClientMatchResult
import com.nexora.capture.matching.ClientMatchingStatus

/**
 * The confidence-evaluation engine (§2/§3 of the confidence/review task) —
 * PURE / stateless: given the upstream classification + matching results, the
 * OCR quality and the extracted metadata, and the documented
 * [ConfidenceProperties], it returns a [ConfidenceEvaluation] whose decision
 * is one of the §3 [ProcessingDecision] values. No DB, no network, so §8's
 * evaluation unit tests run without any Spring context.
 *
 * Strategy — GATES, not an average (§2 "Do not simply average all scores.
 * Use a transparent and explainable evaluation strategy"):
 *
 *   The two confidences stay separate end to end. Each evidence domain has
 *   its own gate, and the decision is the MOST RESTRICTIVE gate that
 *   failed. A high classification confidence can NEVER compensate for an
 *   unreliable client match (§3) because the gates are independent — no
 *   blended score is computed anywhere.
 *
 *   Gate order (first matching domain-terminal outcome wins; quality gates
 *   otherwise accumulate every failure as a reason, so a reviewer sees all
 *   of them):
 *
 *    0. UPSTREAM — a required upstream result is missing/failed
 *       (`upstreamErrors` set or a result is absent)          → PROCESSING_FAILED
 *    1. MATCHING DOMINION — the matcher's own terminal status:
 *       AMBIGUOUS  → AMBIGUOUS (multiple viable clients; a human picks —
 *                    the matcher already refused to arbitrate, §4 of the
 *                    classification task)
 *       UNMATCHED  → UNMATCHED (no reliable client match)
 *
 *    2'. MATCH-DOMINANT AUTO-FILE RULE (owner-approved business rule,
 *        Sprint_4): a SINGLE resolved client — matcher status MATCHED, or
 *        the owner-anchored REVIEW_REQUIRED — with matching confidence
 *        AT/ABOVE [ConfidenceProperties.autoMatchFloor] is by itself a
 *        strong enough identity decision: the document belongs to that
 *        client. In that case the quality gates below do NOT veto the
 *        client decision — their failures become ADVISORY reasons
 *        (still recorded, still explainable) and only decide the PLACEMENT
 *        DEPTH in [com.nexora.capture.filing.FilingService] (the
 *        FY/category template when the metadata is complete, else the
 *        client-file root). Decision: AUTO_PROCESS.
 *    3. BELOW the auto-match floor the classic all-gates posture stands —
 *       a quality-gate failure vetoes, so the document needs a human:
 *       a. CLASSIFICATION GATE — UNCLASSIFIED status, or a confidence
 *          below [ConfidenceProperties.autoClassifyFloor]   → REVIEW_REQUIRED
 *       b. MATCHING GATE — matcher status REVIEW_REQUIRED (a weak single
 *          candidate), or a confidence below
 *          [ConfidenceProperties.autoMatchFloor]            → REVIEW_REQUIRED
 *       c. OCR-QUALITY GATE — the OCR engine's own text confidence
 *          (recorded by the metadata stage on the provenance) below
 *          [ConfidenceProperties.ocrQualityFloor], or absent → REVIEW_REQUIRED
 *          (missing quality is not evidence that the gate passed)
 *       d. METADATA-COMPLETENESS GATE — fewer than
 *          [ConfidenceProperties.metadataCompletenessFloor] of the key
 *          fields present, or CONFLICTING extracted data (the extractor's
 *          MULTIPLE- and AMBIGUOUS- flags, e.g. MULTIPLE_DATES) → REVIEW_REQUIRED
 *
 *   Every gate that fails stores its reason (§3 "explainable"); a passed
 *   pipeline stores the passing reasons too, so AUTO_PROCESS is provable,
 *   not silent.
 *
 * Defaults (documented, configurable in [ConfidenceProperties] — §2 "Do not
 * invent fixed confidence thresholds. Make thresholds configurable and
 * document the initial implementation defaults"):
 *   autoClassifyFloor 0.50 — matches the classifier's minimum for a
 *   determinate type; classification below this floor remains unclassified.
 *   autoMatchFloor    0.90 — a single resolved client at/above this floor
 *   AUTO-FILES on its own (the match-dominant rule, gate 2'): the quality
 *   gates stay advisory above the floor and only shape placement depth.
 *   Ambiguous, unmatched or below-floor matches still require review.
 *   Auto-assigning the wrong client is the costliest mistake in the
 *   pipeline, so only near-certain single-client matches auto-file.
 *   ocrQualityFloor   0.70 — below this the extracted evidence itself is
 *   suspect, whatever the downstream scores say.
 *   metadataCompletenessFloor 0.50 — at least half the key fields must be
 *   present for automation.
 */
object ConfidenceEvaluator {

    /** What the gates consult. All optional — absence is itself evidence. */
    data class EvaluationInput(
        val documentId: String,
        val classification: ClassificationResult?,
        val matching: ClientMatchResult?,
        /** The OCR engine's text confidence, from the metadata provenance (0..1). */
        val ocrQuality: Double?,
        /** The extracted metadata, or null when the metadata row was absent/failed. */
        val metadata: DocumentMetadata?,
        /** The upstream classification row's terminal error, when it failed. */
        val upstreamErrors: String?
    )

    /** The key fields counted for the metadata-completeness gate. */
    private const val KEY_FIELD_COUNT = 7

    private val CONFLICT_FLAGS = setOf(
        "MULTIPLE_COMPANY_NAMES", "MULTIPLE_REG_NUMBERS", "MULTIPLE_DATES",
        "MULTIPLE_VAT_NUMBERS", "AMBIGUOUS_AMOUNT", "AMBIGUOUS_FY"
    )

    fun evaluate(input: EvaluationInput, props: ConfidenceProperties): ConfidenceEvaluation {
        val reasons = mutableListOf<String>()

        // ── gate 0: upstream availability ──────────────────────────────────
        when {
            input.upstreamErrors != null ->
                return terminal(input, ProcessingDecision.PROCESSING_FAILED,
                    listOf("UPSTREAM_FAILED: the classification/matching stage failed — " +
                        input.upstreamErrors),
                    0.0, 0.0)

            input.classification == null || input.matching == null ->
                return terminal(input, ProcessingDecision.PROCESSING_FAILED,
                    listOf("UPSTREAM_MISSING: a required upstream result is not available"),
                    0.0, 0.0)

            else -> { /* proceed */ }
        }
        val classification = input.classification!!
        val matching = input.matching!!

        // ── gate 1: matching-domain terminal outcomes (never blended away) ─
        when (matching.status) {
            ClientMatchingStatus.AMBIGUOUS ->
                return decision(input, ProcessingDecision.AMBIGUOUS,
                    listOf("MULTIPLE_CLIENT_MATCHES: " + matching.candidates.size +
                        " viable candidates — no arbitrary pick; a reviewer selects"),
                    classification, matching)

            ClientMatchingStatus.UNMATCHED ->
                return decision(input, ProcessingDecision.UNMATCHED,
                    matching.reasons + listOf("NO_CLIENT_MATCH: no reliable client match"),
                    classification, matching)

            else -> { /* MATCHED / REVIEW_REQUIRED fall to the gates below */ }
        }

        // ── gate 2': the match-dominant auto-file rule ──────────────────────
        // A SINGLE resolved client at/above the auto-match floor is by itself
        // a strong enough identity decision (owner-approved business rule):
        // the document belongs to that client. Above the floor the quality
        // gates below do NOT veto the client decision — their failures become
        // ADVISORY reasons and only decide the PLACEMENT DEPTH (the
        // FY/category template vs. the client-file root, in FilingService).
        // AMBIGUOUS / UNMATCHED (gate 1) and below-floor matches keep the
        // classic all-gates posture, so wrong-client risk never auto-files.
        val matchDominant =
            (matching.status == ClientMatchingStatus.MATCHED ||
                matching.status == ClientMatchingStatus.REVIEW_REQUIRED) &&
                matching.confidence >= props.autoMatchFloor
        val qualityGates = buildList {
            // a. CLASSIFICATION (gate 3a)
            when {
                classification.status == ClassificationStatus.UNCLASSIFIED ->
                    add("NOT_CLASSIFIED: the document type could not be determined (" +
                        classification.reasons.firstOrNull() + ")")
                classification.confidence < props.autoClassifyFloor ->
                    add("LOW_CLASSIFICATION_CONFIDENCE: " + fmt(classification.confidence) +
                        " < auto floor " + fmt(props.autoClassifyFloor))
                else -> {}
            }
            // b. MATCHING CONFIDENCE (gate 3b) — a veto only BELOW the floor;
            //    above it a single candidate (even matcher-flagged) is a
            //    resolved client, not a weak one.
            val matchGate = when {
                matching.status == ClientMatchingStatus.REVIEW_REQUIRED &&
                    matching.confidence >= props.autoMatchFloor -> null
                matching.status == ClientMatchingStatus.REVIEW_REQUIRED ->
                    "WEAK_CLIENT_MATCH: the matcher flagged this match for review (" +
                        matching.reasons.firstOrNull() + ")"
                matching.confidence < props.autoMatchFloor ->
                    "LOW_MATCHING_CONFIDENCE: " + fmt(matching.confidence) +
                        " < auto floor " + fmt(props.autoMatchFloor) +
                        " — high classification confidence does not compensate"
                else -> null
            }
            if (matchGate != null) add(matchGate)
            // c. OCR QUALITY (gate 3c, fail-closed)
            val ocrGate = when {
                input.ocrQuality == null ->
                    "OCR_QUALITY_MISSING: no OCR quality score is available; automatic filing requires verified OCR quality"
                input.ocrQuality < props.ocrQualityFloor ->
                    "POOR_OCR_QUALITY: engine text confidence " + fmt(input.ocrQuality) +
                        " < floor " + fmt(props.ocrQualityFloor) + " — the evidence is suspect"
                else -> null
            }
            if (ocrGate != null) add(ocrGate)
            // d. METADATA COMPLETENESS + CONFLICTS (gate 3d)
            val metadata = input.metadata
            val metadataCompleteness = if (metadata == null) 0.0 else completenessOf(metadata)
            if (metadata == null) add("METADATA_MISSING: no extracted metadata available")
            else {
                val conflicts = metadata.flags.intersect(CONFLICT_FLAGS)
                if (conflicts.isNotEmpty()) add(
                    "CONFLICTING_EXTRACTED_DATA: " + conflicts.joinToString(", ") +
                        " — conflicting candidates were recorded, none selected"
                )
                if (metadataCompleteness < props.metadataCompletenessFloor) add(
                    "METADATA_INCOMPLETE: " + fmt(metadataCompleteness) + " of key fields present < floor " +
                        fmt(props.metadataCompletenessFloor)
                )
            }
        }

        if (matchDominant) {
            // The client decision stands: AUTO_PROCESS. A clean pass keeps
            // the passing reasons; failing quality gates are recorded as
            // ADVISORY (explainable) and shape placement depth only.
            return evaluation(
                input,
                ProcessingDecision.AUTO_PROCESS,
                if (qualityGates.isEmpty()) listOf(
                    "GATES_PASSED: classification " + fmt(classification.confidence) +
                        " ≥ " + fmt(props.autoClassifyFloor) +
                        "; matching " + fmt(matching.confidence) + " ≥ " + fmt(props.autoMatchFloor) +
                        (input.ocrQuality?.let { "; OCR quality " + fmt(it) + " ≥ " + fmt(props.ocrQualityFloor) } ?: "") +
                        "; metadata " + fmt(input.metadata?.let { completenessOf(it) } ?: 0.0) +
                        " of key fields (≥ " + fmt(props.metadataCompletenessFloor) + "); no conflicts"
                ) else qualityGates + listOf(
                    "ADVISORY: single client match " + fmt(matching.confidence) + " ≥ auto floor " +
                        fmt(props.autoMatchFloor) + " (match-dominant auto-file rule) — the client " +
                        "decision stands; failing quality gates (" + qualityGates.joinToString(" | ") +
                        ") only shape placement depth (FY/category template vs. the client-file root)"
                ),
                classification, matching,
                input.metadata,
                input.metadata?.let { completenessOf(it) } ?: 0.0
            )
        }

        if (qualityGates.isNotEmpty()) {
            val reasons = qualityGates + listOf(
                "REVIEW_REQUIRED: classification=" + classification.status +
                    " (" + fmt(classification.confidence) + "), matching=" + matching.status +
                    " (" + fmt(matching.confidence) + ") — gates: " + qualityGates.joinToString(" ")
            )
            return evaluation(input, ProcessingDecision.REVIEW_REQUIRED, reasons,
                classification, matching, input.metadata,
                input.metadata?.let { completenessOf(it) } ?: 0.0)
        }

        return evaluation(
            input, ProcessingDecision.AUTO_PROCESS,
            listOf("GATES_PASSED: classification " + fmt(classification.confidence) +
                " ≥ " + fmt(props.autoClassifyFloor) +
                "; matching " + fmt(matching.confidence) + " ≥ " + fmt(props.autoMatchFloor) +
                (input.ocrQuality?.let { "; OCR quality " + fmt(it) + " ≥ " + fmt(props.ocrQualityFloor) } ?: "") +
                "; metadata " + fmt(input.metadata?.let { completenessOf(it) } ?: 0.0) +
                " of key fields (≥ " + fmt(props.metadataCompletenessFloor) + "); no conflicts"),
            classification, matching, input.metadata,
            input.metadata?.let { completenessOf(it) } ?: 0.0
        )
    }

    private fun decision(
        input: EvaluationInput, decision: ProcessingDecision, reasons: List<String>,
        classification: ClassificationResult, matching: ClientMatchResult
    ): ConfidenceEvaluation = evaluation(
        input, decision, reasons, classification, matching, input.metadata,
        input.metadata?.let { completenessOf(it) } ?: 0.0
    )

    private fun terminal(
        input: EvaluationInput, decision: ProcessingDecision, reasons: List<String>,
        classConf: Double, matchConf: Double
    ): ConfidenceEvaluation =
        ConfidenceEvaluation(
            documentId = input.documentId,
            classificationConfidence = classConf,
            clientMatchingConfidence = matchConf,
            decision = decision,
            reasons = reasons,
            evidence = Evidence(
                classificationStatus = input.classification?.status?.name ?: "ABSENT",
                matchingStatus = input.matching?.status?.name ?: "ABSENT",
                ocrQuality = input.ocrQuality,
                metadataCompleteness = input.metadata?.let { completenessOf(it) } ?: 0.0,
                metadataFlags = input.metadata?.flags ?: emptyList(),
                metadataAvailable = input.metadata != null
            )
        )

    private fun evaluation(
        input: EvaluationInput, decision: ProcessingDecision, reasons: List<String>,
        classification: ClassificationResult, matching: ClientMatchResult,
        metadata: DocumentMetadata?, completeness: Double
    ) = ConfidenceEvaluation(
        documentId = input.documentId,
        classificationConfidence = round2(classification.confidence),
        clientMatchingConfidence = round2(matching.confidence),
        decision = decision,
        reasons = reasons,
        evidence = Evidence(
            classificationStatus = classification.status.name,
            matchingStatus = matching.status.name,
            ocrQuality = input.ocrQuality,
            metadataCompleteness = round2(completeness),
            metadataFlags = metadata?.flags ?: emptyList(),
            metadataAvailable = metadata != null
        )
    )

    /** Key-field coverage: 7 fields — names, identifiers, address, dates. */
    private fun completenessOf(m: DocumentMetadata): Double {
        val present = listOf(
            m.companyName != null,
            m.clientName != null,
            m.companyRegistrationNumber != null,
            m.clientReferenceNumber != null,
            m.postcodes.isNotEmpty(),
            m.emails.isNotEmpty(),
            m.documentDate != null
        ).count { it }
        return present.toDouble() / KEY_FIELD_COUNT
    }

    private fun fmt(x: Double) = String.format("%.2f", x)
    private fun round2(x: Double) = Math.round(x * 100.0) / 100.0
}
