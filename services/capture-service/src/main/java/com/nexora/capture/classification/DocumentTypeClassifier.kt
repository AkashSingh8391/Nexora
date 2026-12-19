package com.nexora.capture.classification

import com.nexora.capture.domain.DocumentMetadata

/**
 * Rule-based, deterministic document classification (§2/§4/§6).
 *
 * Type identification (WHICH [DocumentType]) is kept separate from the
 * taxonomy mapping (its [DocumentType.category] — one of the 9 fixed PRD
 * [ClassificationCategory] values). No LLM, no paid API: every decision is a
 * transparent keyword rule, so results are reproducible and the reasons are
 * storable (§6 "Store reasons for classification and matching decisions").
 *
 * Evidence rules (§6 "must not depend exclusively on filenames"):
 *  - [ClassificationEvidence.text] is the OCR/extracted text — the primary
 *    signal source.
 *  - [ClassificationEvidence.title] (extracted document title) is searched too.
 *  - [ClassificationEvidence.filename] is CONTEXT ONLY: it is NEVER searched
 *    as a signal source. A document is classified only when its own text or
 *    title carries the type's signals — a file named `statement.pdf` with
 *    empty text is UNCLASSIFIED, not "BANK_STATEMENT".
 *
 * Confidence = (distinct matched signals) / (type's total signals), for the
 * winning type. A type only wins when its confidence ≥
 * [com.nexora.capture.config.DocumentProcessingProperties.minConfidence]
 * (documented default 0.5, configurable) AND it leads the runner-up — a tie
 * or near-tie (within [com.nexora.capture.config.DocumentProcessingProperties.confidenceTieBand])
 * is UNCLASSIFIED with a reason, never an arbitrary pick.
 */
object DocumentTypeClassifier {

    /** What the classifier may look at. [filename] is context, not a signal. */
    data class ClassificationEvidence(
        /** OCR / extracted text (may be empty → nothing to classify on). */
        val text: String? = null,
        /** The extracted document title, when the extractor found one. */
        val title: String? = null,
        /** The stored filename — CONTEXT ONLY, never used for matching. */
        val filename: String? = null,
        /** Extracted structured metadata (provenance for reasons only). */
        val metadata: DocumentMetadata? = null
    )

    data class ClassificationResult(
        val documentType: DocumentType?,
        val category: ClassificationCategory?,
        val status: ClassificationStatus,
        /** 0.0 when UNCLASSIFIED; distinct-matched/total-signals otherwise. */
        val confidence: Double,
        /** Human-readable decision reasons (stored, §6). */
        val reasons: List<String>
    )

    /** Truncate long OCR text before scanning — a 200-page statement must
     *  not make the classifier O(n²); signals are near the front in practice. */
    const val MAX_SCAN_CHARS = 120_000

    fun classify(
        evidence: ClassificationEvidence,
        minConfidence: Double = 0.5,
        tieBand: Double = 0.15
    ): ClassificationResult {
        val haystack = buildString {
            evidence.title?.let { append(it).append('\n') }
            evidence.text?.let { append(it.take(MAX_SCAN_CHARS)) }
        }
        if (haystack.isBlank()) {
            return ClassificationResult(
                documentType = null,
                category = null,
                status = ClassificationStatus.UNCLASSIFIED,
                confidence = 0.0,
                reasons = listOf(
                    "NO_TEXT_EVIDENCE: no extracted text/title to classify on; " +
                        "filenames are never a classification signal (§6)"
                )
            )
        }
        val lowered = haystack.lowercase()

        // Score every type: distinct matched signals out of its total.
        val scored = DocumentType.entries.map { type ->
            val matched = type.signals.filter { lowered.contains(it.lowercase()) }
            Pair(type, if (type.signals.isEmpty()) 0.0 else matched.size.toDouble() / type.signals.size)
        }.filter { it.second > 0.0 }
            .sortedByDescending { it.second }

        val top = scored.firstOrNull() ?: return ClassificationResult(
            null, null, ClassificationStatus.UNCLASSIFIED, 0.0,
            listOf("NO_TYPE_SIGNALS: none of the known document types has a signal present in the text")
        )

        val (winner, winnerScore) = top
        val runnerUp = scored.getOrNull(1)?.second ?: 0.0

        return when {
            // A tie / near-tie: the runner-up is within the tie band of the
            // winner, so no single type clearly wins → UNCLASSIFIED with a
            // reason; never an arbitrary pick (§4/§6).
            winnerScore - runnerUp < tieBand && runnerUp > 0.0 -> ClassificationResult(
                null, null, ClassificationStatus.UNCLASSIFIED, winnerScore,
                listOf(
                    "TYPE_TIE: " +
                        scored.filter { it.second > 0.0 }
                            .map { it.first.name + "=" + String.format("%.2f", it.second) }
                            .joinToString(" ") +
                        " — no type leads by more than the " + tieBand + " tie band; not classified"
                )
            )

            winnerScore < minConfidence -> ClassificationResult(
                null, null, ClassificationStatus.UNCLASSIFIED, winnerScore,
                listOf(
                    "LOW_CONFIDENCE: best type " + winner.name + " matched " + winnerScore +
                        " of its signals, below the minimum " + minConfidence
                )
            )

            else -> {
                val matchedSignals = winner.signals.filter { lowered.contains(it.lowercase()) }
                ClassificationResult(
                    documentType = winner,
                    category = winner.category,
                    status = ClassificationStatus.CLASSIFIED,
                    confidence = winnerScore,
                    reasons = listOf(
                        "TYPE_RULE_MATCHED: " + winner.name + " in " + winner.category +
                            " (confidence " + String.format("%.2f", winnerScore) +
                            ", signals: " + matchedSignals.take(5).joinToString(", ") + ")"
                    )
                )
            }
        }
    }
}
