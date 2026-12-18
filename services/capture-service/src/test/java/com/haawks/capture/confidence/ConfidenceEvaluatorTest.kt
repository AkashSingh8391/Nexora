package com.haawks.capture.confidence

import com.haawks.capture.classification.ClassificationCategory
import com.haawks.capture.classification.ClassificationStatus
import com.haawks.capture.classification.DocumentType
import com.haawks.capture.classification.DocumentTypeClassifier.ClassificationResult
import com.haawks.capture.config.ConfidenceProperties
import com.haawks.capture.domain.DocumentMetadata
import com.haawks.capture.matching.ClientMatchResult
import com.haawks.capture.matching.ClientMatchingStatus
import com.haawks.capture.support.TestData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pure [ConfidenceEvaluator] unit tests — no Spring, no DB. Covers §8's eight
 * evaluation scenarios:
 *  - high classification + high client match   → AUTO_PROCESS
 *  - high classification + low client match     → REVIEW_REQUIRED (no compensation)
 *  - low classification + high client match     → AUTO_PROCESS (match-dominant:
 *    the strong single-client match stands; the weak classification is an
 *    advisory reason that only shapes placement depth)
 *  - both scores low                            → REVIEW_REQUIRED
 *  - missing metadata + strong match            → AUTO_PROCESS (advisory)
 *  - poor OCR + strong match                    → AUTO_PROCESS (advisory)
 *  - conflicting extracted data + strong match  → AUTO_PROCESS (advisory)
 *  - any failing gate + match BELOW the floor   → REVIEW_REQUIRED (all-gates)
 *  - multiple possible client matches           → AMBIGUOUS
 * plus the UNMATCHED and PROCESSING_FAILED terminal paths.
 */
class ConfidenceEvaluatorTest {

    private val props = ConfidenceProperties() // documented defaults

    private fun client(id: String, name: String) =
        com.haawks.capture.matching.ClientRecord(
            id = id, name = name, clientType = null,
            postcode = "W1A 1AA", emails = emptyList(),
            registrationNumber = null, clientReference = null
        )

    /** Full 7-field metadata → completeness 1.0, no conflict flags. */
    private fun fullMetadata() = DocumentMetadata(
        companyName = "ABC Limited",
        clientName = "ABC Limited",
        companyRegistrationNumber = "000456789",
        clientReferenceNumber = "REF-1",
        postcodes = listOf("W1A 1AA"),
        emails = listOf("accounts@abc.co.uk"),
        documentDate = "2026-01-15"
    )

    private fun classified(confidence: Double) = ClassificationResult(
        documentType = DocumentType.BANK_STATEMENT,
        category = ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
        status = ClassificationStatus.CLASSIFIED,
        confidence = confidence,
        reasons = listOf("TYPE_RULE_MATCHED: BANK_STATEMENT")
    )

    private fun matched(status: ClientMatchingStatus, confidence: Double, candidate: String = TestData.CLIENT_A) =
        ClientMatchResult(
            status = status,
            candidate = client(candidate, "ABC Limited"),
            matchedFields = listOf("companyName"),
            confidence = confidence,
            reasons = listOf("EXACT_MATCH")
        )

    private fun evaluate(
        classification: ClassificationResult? = classified(0.98),
        matching: ClientMatchResult? = matched(ClientMatchingStatus.MATCHED, 0.98),
        ocrQuality: Double? = 0.9,
        metadata: DocumentMetadata? = fullMetadata(),
        upstreamErrors: String? = null
    ) = ConfidenceEvaluator.evaluate(
        ConfidenceEvaluator.EvaluationInput(
            documentId = TestData.DOC,
            classification = classification,
            matching = matching,
            ocrQuality = ocrQuality,
            metadata = metadata,
            upstreamErrors = upstreamErrors
        ),
        props
    )

    // ── 1. high / high → AUTO_PROCESS ─────────────────────────────────────

    @Test
    fun `high classification and high client match auto process`() {
        val r = evaluate()
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision)
        assertEquals(0.98, r.classificationConfidence)
        assertEquals(0.98, r.clientMatchingConfidence, "the two scores stay separate (not averaged)")
        assertTrue(r.reasons.joinToString("\n").contains("GATES_PASSED"))
        assertEquals(1.0, r.evidence.metadataCompleteness)
        assertTrue(r.evidence.metadataAvailable)
    }

    @Test
    fun `89 percent client match remains in review`() {
        val r = evaluate(matching = matched(ClientMatchingStatus.MATCHED, 0.89))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, r.decision)
        assertTrue(r.reasons.any { it.contains("LOW_MATCHING_CONFIDENCE") })
    }

    @Test
    fun `90 percent client match reaches the automatic threshold`() {
        val r = evaluate(classification = classified(0.50), matching = matched(ClientMatchingStatus.MATCHED, 0.90))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision)
    }

    @Test
    fun `95 percent client match passes the automatic threshold`() {
        val r = evaluate(matching = matched(ClientMatchingStatus.MATCHED, 0.95))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision)
    }

    @Test
    fun `an owner-anchored manual-review match at 95 percent still auto processes under the match-dominant rule`() {
        // REVIEW_REQUIRED status = the matcher's owner-anchor / name-dissimilar
        // case: a SINGLE resolved client. At/above the floor it is not a
        // "weak" match — the client decision stands (placement depth may
        // degrade, the client does not).
        val r = evaluate(matching = matched(ClientMatchingStatus.REVIEW_REQUIRED, 0.95))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision)
    }

    @Test
    fun `an owner-anchored manual-review match below the floor remains a weak match`() {
        val r = evaluate(matching = matched(ClientMatchingStatus.REVIEW_REQUIRED, 0.89))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, r.decision)
        assertTrue(r.reasons.any { it.contains("WEAK_CLIENT_MATCH") })
    }

    @Test
    fun `classification below the floor is advisory for a strong match, still a veto below the floor`() {
        val r = evaluate(classification = classified(0.49))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: a 0.98 single-client match stands on its own")
        val joined = r.reasons.joinToString("\n")
        assertTrue(joined.contains("LOW_CLASSIFICATION_CONFIDENCE"), "the weak type is still recorded")
        assertTrue(joined.contains("ADVISORY"), "the reason is flagged advisory, not a veto")

        val weak = evaluate(classification = classified(0.49), matching = matched(ClientMatchingStatus.MATCHED, 0.80))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, weak.decision,
            "below the 0.90 floor the classic all-gates posture vetoes")
        assertTrue(weak.reasons.any { it.contains("LOW_CLASSIFICATION_CONFIDENCE") })
    }

    // ── 2. high class / low match → REVIEW_REQUIRED (no compensation) ──────

    @Test
    fun `high classification cannot compensate a low client match`() {
        val r = evaluate(matching = matched(ClientMatchingStatus.MATCHED, 0.70))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, r.decision)
        assertEquals(0.98, r.classificationConfidence, "classification was strong but the match is weak")
        assertTrue(
            r.reasons.any { it.contains("LOW_MATCHING_CONFIDENCE") && it.contains("does not compensate") },
            "the explicit non-compensation reason is stored"
        )
    }

    // ── 3. low class / high match → AUTO_PROCESS (match-dominant) ─────────

    @Test
    fun `low classification and high client match auto processes, the weak type stays advisory`() {
        val r = evaluate(classification = classified(0.49))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: the 0.98 single-client match stands; placement depth degrades")
        assertEquals(0.98, r.clientMatchingConfidence, "the two scores stay separate (not averaged)")
        assertTrue(r.reasons.any { it.contains("LOW_CLASSIFICATION_CONFIDENCE") }, "the weak type is recorded")
        assertTrue(r.reasons.any { it.contains("ADVISORY") }, "and flagged advisory, not a veto")
    }

    // ── 4. both low → REVIEW_REQUIRED ──────────────────────────────────────

    @Test
    fun `both confidence scores low requires review with both reasons`() {
        val r = evaluate(classification = classified(0.49), matching = matched(ClientMatchingStatus.MATCHED, 0.60))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, r.decision)
        val joined = r.reasons.joinToString("\n")
        assertTrue(joined.contains("LOW_CLASSIFICATION_CONFIDENCE"))
        assertTrue(joined.contains("LOW_MATCHING_CONFIDENCE"), "both failing gates are recorded")
    }

    // ── 5. missing metadata: advisory under a strong match, a veto below ──

    @Test
    fun `missing metadata is advisory for a strong match, a veto below the floor`() {
        val r = evaluate(metadata = null)
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: a 0.98 single-client match auto-files (placement degrades to the client root)")
        assertTrue(r.reasons.any { it.contains("METADATA_MISSING") }, "the missing metadata is still recorded")
        assertTrue(r.reasons.any { it.contains("ADVISORY") })
        assertEquals(0.0, r.evidence.metadataCompleteness)
        assertTrue(!r.evidence.metadataAvailable)

        val weak = evaluate(metadata = null, matching = matched(ClientMatchingStatus.MATCHED, 0.80))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, weak.decision,
            "below the 0.90 floor the classic all-gates posture vetoes")
        assertTrue(weak.reasons.any { it.contains("METADATA_MISSING") })
    }

    // ── 6. poor OCR output: advisory under a strong match, a veto below ────

    @Test
    fun `poor OCR text quality is advisory for a strong match, a veto below the floor`() {
        val r = evaluate(ocrQuality = 0.55)
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: the strong client decision stands despite suspect OCR text")
        assertTrue(r.reasons.any { it.contains("POOR_OCR_QUALITY") })
        assertTrue(r.reasons.any { it.contains("ADVISORY") })
        assertEquals(0.55, r.evidence.ocrQuality)

        val weak = evaluate(ocrQuality = 0.55, matching = matched(ClientMatchingStatus.MATCHED, 0.80))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, weak.decision)
        assertTrue(weak.reasons.any { it.contains("POOR_OCR_QUALITY") })
    }

    @Test
    fun `an unrecorded OCR quality is advisory for a strong match, a veto below the floor`() {
        val r = evaluate(ocrQuality = null)
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: a strong client match is not blocked by unrecorded OCR quality")
        assertTrue(r.reasons.any { it.contains("OCR_QUALITY_MISSING") })
        assertTrue(r.reasons.any { it.contains("ADVISORY") })
        assertTrue(r.evidence.ocrQuality == null)

        val weak = evaluate(ocrQuality = null, matching = matched(ClientMatchingStatus.MATCHED, 0.80))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, weak.decision,
            "below the floor, unrecorded quality still fails closed")
        assertTrue(weak.reasons.any { it.contains("OCR_QUALITY_MISSING") })
    }

    // ── 7. conflicting extracted data: advisory under a strong match, a veto below ──

    @Test
    fun `conflicting extracted data is advisory for a strong match, a veto below the floor`() {
        val conflicting = fullMetadata().copy(
            documentDate = null, // pick() left it null on conflict
            flags = listOf("MULTIPLE_DATES", "AMBIGUOUS_AMOUNT")
        )
        val r = evaluate(metadata = conflicting)
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: a 0.98 single-client match stands despite conflicting extracts")
        val joined = r.reasons.joinToString("\n")
        assertTrue(joined.contains("CONFLICTING_EXTRACTED_DATA"))
        assertTrue(joined.contains("MULTIPLE_DATES"))
        assertTrue(joined.contains("AMBIGUOUS_AMOUNT"))
        assertTrue(joined.contains("ADVISORY"), "the conflict is recorded but advisory above the floor")
        // Completeness is still 6/7 ≈ 0.86 ≥ the 0.50 floor — the CONFLICT
        // flag alone is the only failing gate; METADATA_INCOMPLETE is separate.
        assertTrue(!joined.contains("METADATA_INCOMPLETE"))

        val weak = evaluate(metadata = conflicting, matching = matched(ClientMatchingStatus.MATCHED, 0.80))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, weak.decision,
            "below the floor, conflicting data vetoes (the reviewer must resolve it)")
        assertTrue(weak.reasons.any { it.contains("CONFLICTING_EXTRACTED_DATA") })
    }

    @Test
    fun `incomplete metadata below the completeness floor is advisory for a strong match, a veto below the floor`() {
        // Only companyName present → 1/7 ≈ 0.14 < 0.50 floor.
        val sparse = DocumentMetadata(companyName = "ABC Limited")
        val r = evaluate(metadata = sparse)
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: thin metadata only degrades placement depth, not the client decision")
        assertTrue(r.reasons.any { it.contains("METADATA_INCOMPLETE") })
        assertTrue(r.reasons.any { it.contains("ADVISORY") })
        assertEquals(0.14, r.evidence.metadataCompleteness)

        val weak = evaluate(metadata = sparse, matching = matched(ClientMatchingStatus.MATCHED, 0.80))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, weak.decision)
        assertTrue(weak.reasons.any { it.contains("METADATA_INCOMPLETE") })
    }

    @Test
    fun `complete metadata with only non-conflict flags still auto processes`() {
        val r = evaluate(metadata = fullMetadata().copy(flags = listOf("TEXT_TRUNCATED")))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision, "TEXT_TRUNCATED is not a conflict flag")
    }

    // ── 8. multiple possible client matches → AMBIGUOUS ────────────────────

    @Test
    fun `multiple viable client matches decide AMBIGUOUS, not a pick`() {
        val ambiguous = ClientMatchResult(
            status = ClientMatchingStatus.AMBIGUOUS,
            candidate = null,
            candidates = listOf(client(TestData.CLIENT_A, "ABC Limited"), client(TestData.CLIENT_B, "ABC Limited")),
            confidence = 0.0,
            reasons = listOf("MULTIPLE_CANDIDATES: 2 clients at/above the review floor")
        )
        val r = evaluate(matching = ambiguous)
        assertEquals(ProcessingDecision.AMBIGUOUS, r.decision)
        assertTrue(r.reasons.any { it.contains("MULTIPLE_CLIENT_MATCHES") && it.contains("2 viable candidates") })
    }

    // ── UNMATCHED terminal path ─────────────────────────────────────────────

    @Test
    fun `no reliable client match decides UNMATCHED and carries the matcher reasons`() {
        val unmatched = ClientMatchResult(
            status = ClientMatchingStatus.UNMATCHED,
            candidate = null,
            confidence = 0.0,
            reasons = listOf("NO_MATCH: no candidate reached the review floor")
        )
        val r = evaluate(matching = unmatched)
        assertEquals(ProcessingDecision.UNMATCHED, r.decision)
        val joined = r.reasons.joinToString("\n")
        assertTrue(joined.contains("NO_CLIENT_MATCH"))
        assertTrue(joined.contains("NO_MATCH: no candidate reached the review floor"),
            "the matcher's own reasons are preserved")
    }

    // ── PROCESSING_FAILED terminal paths ────────────────────────────────────

    @Test
    fun `a failed upstream stage decides PROCESSING_FAILED`() {
        val r = evaluate(upstreamErrors = "METADATA_FAILED: EXTRACTION_FAILED: timeout")
        assertEquals(ProcessingDecision.PROCESSING_FAILED, r.decision)
        assertTrue(r.reasons.any { it.contains("UPSTREAM_FAILED") })
        assertEquals(0.0, r.classificationConfidence, "no fabricated scores on failure")
        assertEquals(0.0, r.clientMatchingConfidence)
    }

    @Test
    fun `a missing required upstream result decides PROCESSING_FAILED`() {
        val r = evaluate(classification = classified(0.99), matching = null)
        assertEquals(ProcessingDecision.PROCESSING_FAILED, r.decision)
        assertTrue(r.reasons.any { it.contains("UPSTREAM_MISSING") })
    }
}
