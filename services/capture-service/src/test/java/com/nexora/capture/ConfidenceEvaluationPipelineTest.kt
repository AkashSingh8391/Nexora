package com.nexora.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.confidence.ConfidenceRecord
import com.nexora.capture.confidence.ProcessingDecision
import com.nexora.capture.classification.ClassificationCategory
import com.nexora.capture.classification.ClassificationStatus
import com.nexora.capture.classification.DocumentType
import com.nexora.capture.classification.DocumentTypeClassifier.ClassificationResult
import com.nexora.capture.domain.DocumentMetadata
import com.nexora.capture.domain.ExtractionProvenance
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.event.DocumentClassifiedEvent
import com.nexora.capture.matching.ClientMatchResult
import com.nexora.capture.matching.ClientMatchingStatus
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.store.DocumentConfidenceStore
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * The confidence-evaluation + review-queue pipeline against a real (H2) DB,
 * driving [ConfidenceEvaluationService.handle] directly (no broker — the
 * on-the-wire path runs through the same `handle`).
 *
 * The upstream rows (`document_classification`, `document_metadata`, `files`)
 * are seeded raw, then the confidence stage reads them and decides:
 *  - high/high AUTO_PROCESS → confidence row only, NO queue item
 *  - REVIEW_REQUIRED / UNMATCHED / AMBIGUOUS → a PENDING queue item + a sealed
 *    `document_review.enqueued` audit event
 *  - PROCESSING_FAILED (owned doc / missing classification row) → confidence
 *    row + staff queue item; non-owned docs remain fail-closed with no disclosure
 *  - a replayed event refreshes the single confidence row (idempotent)
 *  - a DECIDED queue item is left untouched by a re-evaluation (upsertIfOpen)
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class ConfidenceEvaluationPipelineTest {

    @Autowired private lateinit var service: ConfidenceEvaluationService
    @Autowired private lateinit var confStore: DocumentConfidenceStore
    @Autowired private lateinit var queueStore: DocumentReviewQueueStore
    @Autowired private lateinit var storage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var confidenceProperties: com.nexora.capture.config.ConfidenceProperties
    @Autowired private lateinit var filingProperties: com.nexora.capture.filing.FilingProperties
    @Autowired private lateinit var processingProperties: com.nexora.capture.config.DocumentProcessingProperties

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        storage.reset()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        storage.reset()
    }

    private inline fun <T> withTenant(block: () -> T): T {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try { block() } finally { TenantContext.clear() }
    }

    // ── seeding ─────────────────────────────────────────────────────────────

    private fun seedDocument() {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type) " +
                "VALUES (?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY, "application/pdf"
        )
    }

    private fun seedClient(id: String, name: String) {
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?,?,?,?,?,?,?)",
            id, TestData.TENANT, TestData.FIRM, name, "{'accounts@abc.co.uk'}", "W1A 1AA", "{}"
        )
    }

    private fun seedClassification(
        classConf: Double, matchConf: Double,
        matchStatus: ClientMatchingStatus = ClientMatchingStatus.MATCHED,
        candidate: String? = TestData.CLIENT_A,
        candidate2: String? = null,
        errors: String? = null,
        classifyStatus: ClassificationStatus = ClassificationStatus.CLASSIFIED
    ) {
        val record = ClassificationRecord(
            documentId = TestData.DOC,
            classification = ClassificationResult(
                documentType = DocumentType.BANK_STATEMENT,
                category = ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
                status = classifyStatus,
                confidence = classConf,
                reasons = listOf("TYPE_RULE_MATCHED: BANK_STATEMENT")
            ),
            clientMatching = ClientMatchResult(
                status = matchStatus,
                candidate = candidate?.let {
                    com.nexora.capture.matching.ClientRecord(it, "ABC Limited", null, "W1A 1AA", listOf("accounts@abc.co.uk"), null, null)
                },
                candidates = buildList {
                    if (candidate != null) add(com.nexora.capture.matching.ClientRecord(candidate, "ABC Limited", null, "W1A 1AA", emptyList(), null, null))
                    candidate2?.let { add(com.nexora.capture.matching.ClientRecord(it, "ABC Ltd", null, "W1A 1AA", emptyList(), null, null)) }
                },
                matchedFields = listOf("companyName"),
                confidence = matchConf,
                reasons = listOf("EXACT_MATCH: companyName")
            ),
            clientName = "ABC Limited",
            version = 1
        )
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, document_type, category, " +
                " classification_status, classification_confidence, matching_status, matched_client_id, " +
                " matching_confidence, result, document_excerpt, errors, processed_at, updated_at) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW(),NOW())",
            UUID.randomUUID().toString(), TestData.TENANT, TestData.FIRM, TestData.DOC, "seed-cls",
            "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", classifyStatus.name, classConf,
            matchStatus.name, candidate, matchConf,
            objectMapper.writeValueAsString(record), "Bank Statement...", errors
        )
    }

    private fun seedMetadata(
        status: MetadataExtractionStatus = MetadataExtractionStatus.EXTRACTED,
        ocrConfidence: Double? = 0.9,
        conflictFlags: List<String> = emptyList(),
        errors: String? = null
    ) {
        val meta = DocumentMetadata(
            companyName = "ABC Limited", clientName = "ABC Limited",
            companyRegistrationNumber = "000456789", clientReferenceNumber = "REF-1",
            postcodes = listOf("W1A 1AA"), emails = listOf("accounts@abc.co.uk"),
            documentDate = if (conflictFlags.any { it == "MULTIPLE_DATES" }) null else "2026-01-15",
            flags = conflictFlags
        )
        val prov = ExtractionProvenance(provider = "wire-test", pages = 1, confidence = ocrConfidence, source = "event")
        jdbc.update(
            "INSERT INTO tenant_common.document_metadata " +
                "(id, tenant_id, firm_id, document_id, document_version, client_file_id, ocr_event_id, " +
                " text_sha256, status, errors, metadata, provenance, extracted_at, updated_at) " +
                "VALUES (?,?,?,?,1,?,?,?,?,?,?,?,NOW(),NOW())",
            UUID.randomUUID().toString(), TestData.TENANT, TestData.FIRM, TestData.DOC,
            TestData.CLIENT_FILE, "seed-meta", "sha", status.name, errors,
            objectMapper.writeValueAsString(meta), objectMapper.writeValueAsString(prov)
        )
    }

    private fun event(id: String) = DocumentClassifiedEvent(
        eventId = id,
        eventType = DocumentClassifiedEvent.EVENT_TYPE,
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = TestData.DOC,
        classificationStatus = "CLASSIFIED",
        matchingStatus = "MATCHED"
    )

    private fun confRow(): DocumentConfidenceStore.ConfidenceRow? =
        withTenant { confStore.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM) }

    private fun queueRow(): DocumentReviewQueueStore.QueueRow? =
        withTenant { queueStore.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM) }

    private fun auditCount(action: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action
        )["n"] as Number).toInt()

    // ── Runtime-bound defaults and pipeline decisions ─────────────────────

    @Test
    fun `Spring runtime binds the 50 percent classification and 90 percent match floors with auto filing on`() {
        assertEquals(0.50, confidenceProperties.autoClassifyFloor)
        assertEquals(0.90, confidenceProperties.autoMatchFloor)
        assertEquals(true, filingProperties.autoFileEnabled)
        assertEquals(true, processingProperties.ocrCompletedPublishEnabled)
        assertEquals(true, processingProperties.metadataPublishEnabled)
        assertEquals(true, processingProperties.classifiedPublishEnabled)
    }

    // ── 1. high/high → AUTO_PROCESS, no queue item ─────────────────────────

    @Test
    fun `high classification and high matching auto process with no queue item`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClassification(classConf = 0.98, matchConf = 0.98)
        seedMetadata()

        val r = service.handle(event("conf-auto"))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision)
        assertEquals("CLASSIFIED", r.evidence.classificationStatus, "the UPSTREAM classification status is recorded in evidence")

        val row = confRow()!!
        assertEquals("AUTO_PROCESS", row.decision)
        val record = objectMapper.readValue(row.resultJson, ConfidenceRecord::class.java)
        assertEquals("AUTO_PROCESSED", record.review.status)
        assertEquals(TestData.CLIENT_A, record.review.suggestedClientId)
        assertNull(queueRow(), "AUTO_PROCESS never creates a review-queue item")
        assertEquals(0, auditCount("document_review.enqueued"))
    }

    // ── 2. low matching → REVIEW_REQUIRED → enqueued + audit ───────────────

    @Test
    fun `a low client match requires review and is enqueued with an audit event`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClassification(classConf = 0.98, matchConf = 0.70)
        seedMetadata()

        val r = service.handle(event("conf-review"))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, r.decision)

        val row = confRow()!!
        assertEquals("REVIEW_REQUIRED", row.decision)
        val q = queueRow()!!
        assertEquals(com.nexora.capture.review.ReviewStatus.PENDING, q.status)
        assertEquals(TestData.CLIENT_A, q.suggestedClientId, "the single candidate is the suggested client")
        assertEquals("BANK_STATEMENT", q.documentType, "the queue row carries the classified document type")
        assertEquals("SOURCE_FINANCIAL_RECORDS", q.category)
        assertTrue(q.reviewReason?.startsWith("REVIEW_REQUIRED") == true, "the queue reason carries the decision")
        assertEquals(1, auditCount("document_review.enqueued"), "the enqueue is sealed into the audit chain")
    }

    // ── 3. idempotent replay → one confidence row, one queue row ───────────

    @Test
    fun `a replayed classified event refreshes the rows, never duplicates them`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClassification(classConf = 0.98, matchConf = 0.70)
        seedMetadata()

        service.handle(event("conf-dup-1"))
        service.handle(event("conf-dup-2"))

        assertEquals(1, jdbcCount("document_confidence", TestData.DOC))
        assertEquals(1, jdbcCount("document_review_queue", TestData.DOC))
        val row = confRow()!!
        assertEquals("conf-dup-2", row.ocrEventId, "latest-wins")
    }

    // ── 4. UNMATCHED + AMBIGUOUS enqueue with the right suggestion ─────────

    @Test
    fun `an unmatched result enqueues with no suggested client`() {
        seedDocument()
        seedClassification(classConf = 0.98, matchConf = 0.0, matchStatus = ClientMatchingStatus.UNMATCHED, candidate = null)
        seedMetadata()

        assertEquals(ProcessingDecision.UNMATCHED, service.handle(event("conf-unm")).decision)
        val q = queueRow()!!
        assertEquals(com.nexora.capture.review.ReviewStatus.PENDING, q.status)
        assertNull(q.suggestedClientId, "no candidate → no suggestion")
    }

    @Test
    fun `an ambiguous result enqueues with the first candidate as suggestion`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "ABC Ltd")
        // candidate (winner slot) holds the first of the two viable clients —
        // the service's suggestion falls back to the candidate/first-candidate.
        seedClassification(classConf = 0.98, matchConf = 0.0, matchStatus = ClientMatchingStatus.AMBIGUOUS,
            candidate = TestData.CLIENT_A, candidate2 = TestData.CLIENT_B)
        seedMetadata()

        val r = service.handle(event("conf-amb"))
        assertEquals(ProcessingDecision.AMBIGUOUS, r.decision)
        val record = objectMapper.readValue(confRow()!!.resultJson, ConfidenceRecord::class.java)
        assertEquals(TestData.CLIENT_A, record.review.suggestedClientId, "the first candidate is a suggestion only")
        assertNotNull(queueRow())
    }

    // ── 5. fail-closed: non-owned document writes nothing ──────────────────

    @Test
    fun `a classified event for a non-owned document fails closed and writes nothing`() {
        seedDocument() // files row for TestData.DOC, not OTHER_DOC
        seedClassification(classConf = 0.98, matchConf = 0.98)
        seedMetadata()

        val r = service.handle(DocumentClassifiedEvent(
            eventId = "conf-xdoc", eventType = DocumentClassifiedEvent.EVENT_TYPE,
            tenantId = TestData.TENANT, firmId = TestData.FIRM,
            documentId = TestData.OTHER_DOC,
            classificationStatus = "CLASSIFIED", matchingStatus = "MATCHED"
        ))
        assertEquals(ProcessingDecision.PROCESSING_FAILED, r.decision)
        assertTrue(r.reasons.any { it.contains("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM") })
        assertNull(confRow(), "the scoped confidence read finds nothing (OTHER_DOC)")
        assertEquals(0, jdbcCount("document_confidence", TestData.OTHER_DOC))
        assertEquals(0, jdbcCount("document_review_queue", TestData.OTHER_DOC), "no queue item for a document we don't own")
    }

    // ── 6. missing classification row → PROCESSING_FAILED, staff queue ─────

    @Test
    fun `a missing upstream classification row is visible in staff review queue`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedMetadata() // no classification row

        val r = service.handle(event("conf-nocls"))
        assertEquals(ProcessingDecision.PROCESSING_FAILED, r.decision)
        assertTrue(r.reasons.any { it.contains("CLASSIFICATION_ROW_MISSING") })
        assertNotNull(confRow(), "a terminal confidence row IS written")
        assertEquals("PROCESSING_FAILED", confRow()!!.decision)
        assertEquals(com.nexora.capture.review.ReviewStatus.PENDING, queueRow()!!.status)
        assertTrue(queueRow()!!.reviewReason?.contains("PROCESSING_FAILED") == true)
        assertEquals(1, auditCount("document_review.enqueued"))
    }

    // ── 7. metadata conflict → REVIEW_REQUIRED with the conflict reason ────

    @Test
    fun `conflicting extracted data below the match floor requires review and records the conflict`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        // Below the 0.90 floor the match-dominant rule does not apply: the
        // classic all-gates posture vetoes, so a conflicting extraction holds
        // the document for a human.
        seedClassification(classConf = 0.98, matchConf = 0.89)
        seedMetadata(conflictFlags = listOf("MULTIPLE_DATES", "AMBIGUOUS_AMOUNT"))

        val r = service.handle(event("conf-conflict"))
        assertEquals(ProcessingDecision.REVIEW_REQUIRED, r.decision)
        assertTrue(r.reasons.any { it.contains("CONFLICTING_EXTRACTED_DATA") })
        assertNotNull(queueRow())
    }

    @Test
    fun `conflicting extracted data above the match floor is advisory and auto files`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClassification(classConf = 0.98, matchConf = 0.98)
        seedMetadata(conflictFlags = listOf("MULTIPLE_DATES", "AMBIGUOUS_AMOUNT"))

        val r = service.handle(event("conf-conflict-auto"))
        assertEquals(ProcessingDecision.AUTO_PROCESS, r.decision,
            "match-dominant: the strong single-client match stands; the conflict is advisory")
        assertTrue(r.reasons.any { it.contains("CONFLICTING_EXTRACTED_DATA") })
        assertTrue(r.reasons.any { it.contains("ADVISORY") })
        assertNull(queueRow(), "an auto-processed document skips the review queue")
    }

    // ── 8. a DECIDED queue item is untouched by a re-evaluation ────────────

    @Test
    fun `a reviewer decision is final — a re-evaluation does not re-open it`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClassification(classConf = 0.98, matchConf = 0.70)
        seedMetadata()
        service.handle(event("conf-final-1"))

        // A reviewer approves it.
        withTenant {
            queueStore.recordDecision(
                documentId = TestData.DOC, tenantId = TestData.TENANT, firmId = TestData.FIRM,
                decision = com.nexora.capture.review.ReviewStatus.APPROVED, reviewerUserId = TestData.USER_ADMIN,
                assignedClientId = null, assignedDocumentType = null, assignedCategory = null, reviewNotes = "ok"
            )
        }

        // A re-evaluation (re-OCR) arrives while the item is decided.
        service.handle(event("conf-final-2"))
        assertEquals(com.nexora.capture.review.ReviewStatus.APPROVED, queueRow()!!.status,
            "the human decision is preserved; the pipeline did not re-open it")
        assertEquals(1, jdbcCount("document_review_queue", TestData.DOC))
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun jdbcCount(table: String, documentId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.$table WHERE document_id = ?", documentId
        )["n"] as Number).toInt()
}
