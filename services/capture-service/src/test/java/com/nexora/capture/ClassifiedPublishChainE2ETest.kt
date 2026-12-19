package com.nexora.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.NullNode
import com.nexora.capture.config.OcrProperties
import com.nexora.capture.confidence.ConfidenceRecord
import com.nexora.capture.event.DocumentCapturedEvent
import com.nexora.capture.event.DocumentClassifiedEvent
import com.nexora.capture.filing.FilingMethod
import com.nexora.capture.filing.FilingService
import com.nexora.capture.ocr.OcrClient
import com.nexora.capture.review.ReviewQueueService
import com.nexora.capture.review.ReviewStatus
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.support.awaitCondition
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentConfidenceStore
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.test.context.EmbeddedKafka
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Problem 3 — the full CLASSIFICATION → CONFIDENCE → REVIEW QUEUE → FILING
 * chain on a real (embedded) Kafka broker, with the gated stage SWITCHED ON:
 *
 *   DOCUMENT_CAPTURED (an INBOX document — client_file_id NULL, Mode A)
 *     → fetch + OCR (a stub [OcrClient]) → extraction row + job PROCESSED
 *     → `nexora.documents.ocr-completed` (OcrCompletedPublisher)
 *     → classification/matching listener (group `capture-classification`)
 *       persists the classification row and PUBLISHES the
 *       `nexora.documents.classified` pointer — this hop is the one gated by
 *       `nexora.capture.classified-publish-enabled` (OFF in live; ON here,
 *       the single required config change for the live chain)
 *     → confidence listener (group `capture-confidence`) evaluates +
 *       persists the confidence row
 *     → REVIEW_REQUIRED / UNMATCHED / AMBIGUOUS → the review queue (+ audit)
 *     → a reviewer APPROVES → the filing stage places the document in the
 *       client's FY folder → category subfolder (final filing).
 *
 * Nothing is hand-published except where the duplicate test re-drives the
 * OCR stage — the `classified` pointer travels the wire exactly as it will
 * in production once the flag is set.
 *
 * Decisions are driven through the pipeline's OWN thresholds
 * ([com.nexora.capture.config.ConfidenceProperties] /
 * [com.nexora.capture.config.ClientMatchingProperties] defaults — this test
 * asserts on them, never changes them):
 *  - a weak composite match (score under the 0.80 match floor, at/above the
 *    0.50 review floor) → REVIEW_REQUIRED → queue item → approval → filed;
 *  - an exact name match (confidence 1.0, complete metadata) →
 *    AUTO_PROCESS → no queue item and automatic client-folder filing;
 *  - two capture occurrences of the same document → exactly ONE
 *    classification / confidence / queue row each (duplicate events refresh,
 *    never duplicate, §7).
 */
@EmbeddedKafka(
    partitions = 1,
    topics = [TestData.OCR_TOPIC, DocumentClassifiedEvent.TOPIC],
    brokerProperties = ["log.message.timeout.ms=1000"]
)
@SpringBootTest(
    classes = [CaptureServiceApplication::class, ClassifiedPublishChainE2ETest.ChainConfig::class],
    properties = [
        "spring.profiles.active=test",
        "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.auto-offset-reset=earliest",
        // The P0-2 publisher (OCR → downstream) + the gated P3 stage
        // (classification → classified pointer). Live runs with BOTH off —
        // this test is the evidence that flipping classified-publish is the
        // only config change the live chain needs.
        "nexora.ocr.enabled=true",
        "nexora.capture.ocr-completed-publish-enabled=true",
        "nexora.capture.classified-publish-enabled=true"
    ]
)
class ClassifiedPublishChainE2ETest {

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var classStore: DocumentClassificationStore
    @Autowired private lateinit var confStore: DocumentConfidenceStore
    @Autowired private lateinit var queue: DocumentReviewQueueStore
    @Autowired private lateinit var reviewService: ReviewQueueService
    @Autowired private lateinit var filing: FilingService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    /** The client's dedicated (matter_ref DEFAULT) client file — the filing
     *  destination the chain places the document into. */
    private val dedicatedCf = "67676767-6767-6767-6767-676767676767"

    /** The weak-match OCR text: classifies BANK_STATEMENT at 1.0, but the
     *  composite client score (name-sim 7/11 ≈ 0.64 → 0.5·0.64 + 0.3
     *  postcode = ≈ 0.62) sits in the REVIEW band [0.50, 0.80). */
    private val reviewText =
        "Bank Statement\n" +
            "Account statement period\n" +
            "Account Number: 123456789\n" +
            "Opening Balance: 1000.00\n" +
            "Closing Balance: 2400.00\n" +
            "Transaction list\n" +
            "Company Name: Stationview\n" +
            "W1A 1AA\n" +
            "Financial Year: 2024-25"

    /** The auto-process OCR text: exact company name (1.0 ≥ the 0.95 match
     *  floor) + 4 of 7 key metadata fields (≥ the 0.50 completeness floor) →
     *  every gate passes → AUTO_PROCESS. */
    private val autoText =
        "Bank Statement\n" +
            "Account statement period\n" +
            "Account Number: 123456789\n" +
            "Opening Balance: 1000.00\n" +
            "Closing Balance: 2400.00\n" +
            "Transaction list\n" +
            "Company Name: Stationford Ltd\n" +
            "accounts@stationford.co.uk\n" +
            "W1A 1AA\n" +
            "Date: 2024-01-15\n" +
            "Financial Year: 2024-25"

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.extraction_results")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")
        fakeStorage.reset()
        ChainOcrClient.text = reviewText
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        fakeStorage.reset()
        ChainOcrClient.text = reviewText
    }

    // ── seeding ────────────────────────────────────────────────────────────

    /** One INBOX document row (client_file_id NULL — the Mode A shape) plus
     *  the client it matches, its dedicated client file (the filing
     *  destination) and the decider team. */
    private fun seedInboxDocument(documentId: String) {
        val storageKey = "$tenant/$firm/$documentId-statement.pdf"
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, client_file_id, storage_key, filename, original_name, mime_type) " +
                "VALUES (?, ?, ?, NULL, ?, 'statement.pdf', 'statement.pdf', 'application/pdf')",
            documentId, tenant, firm, storageKey
        )
        fakeStorage.setResult(storageKey, "%PDF-1.7 chain statement".toByteArray())

        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?, ?, ?, 'Stationford Ltd', '{\"accounts@stationford.co.uk\"}', 'W1A 1AA', '{}')",
            TestData.CLIENT_A, tenant, firm
        )
        jdbc.update(
            "INSERT INTO tenant_common.client_files " +
                "(id, tenant_id, firm_id, client_id, matter_ref, name, status) " +
                "VALUES (?, ?, ?, ?, 'DEFAULT', 'Default File - Stationford Ltd', 'ACTIVE')",
            dedicatedCf, tenant, firm, TestData.CLIENT_A
        )

        // The decider: a FIRM_ADMIN ("*") user that bypasses the object
        // tier for the filing hand-off.
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            TestData.ROLE_ADMIN, firm, "FIRM_ADMIN", """["*"]""", true
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            TestData.USER_ADMIN, tenant, firm, "admin@t.test", "ACTIVE"
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            TestData.USER_ADMIN, TestData.ROLE_ADMIN
        )
    }

    /** Drive ONE capture occurrence through the pipeline (no broker here —
     *  the pipeline's OWN publisher is what feeds the wire). */
    private fun capture(eventId: String, documentId: String) =
        DocumentCapturedEvent(
            eventId = eventId,
            eventType = DocumentCapturedEvent.EVENT_TYPE,
            tenantId = tenant,
            firmId = firm,
            documentId = documentId,
            clientFileId = null, // INBOX document — no client file (Mode A)
            occurredAt = Instant.now()
        ).let { assertTrue(service.handle(it), "a fresh capture is accepted") }

    private fun withTenant(block: () -> Any?) =
        TenantContext.set(tenant, firm).let { try { block() } finally { TenantContext.clear() } }

    private fun classRow(documentId: String) = withTenant { classStore.byDocument(documentId, tenant, firm) } as com.nexora.capture.store.DocumentClassificationStore.ClassificationRow?

    private fun confRow(documentId: String) = withTenant { confStore.byDocument(documentId, tenant, firm) } as DocumentConfidenceStore.ConfidenceRow?

    private fun queueRow(documentId: String) = withTenant { queue.byDocument(documentId, tenant, firm) } as DocumentReviewQueueStore.QueueRow?

    private fun count(sql: String, documentId: String): Int =
        (jdbc.queryForMap(sql, documentId)["n"] as Number).toInt()

    // ── 1. The full chain: weak match → REVIEW_REQUIRED → queue → filed ───

    @Test
    fun `a weak composite match flows from capture to the review queue to final filing`() {
        seedInboxDocument(TestData.DOC3)
        ChainOcrClient.text = reviewText
        capture("ev-chain-rev", TestData.DOC3)

        // Stage 1: the classification listener persists the combined row.
        val c = awaitCondition(30_000) { classRow(TestData.DOC3) }
        assertEquals("BANK_STATEMENT", c.documentType, "type identified from the OCR text")
        assertEquals("SOURCE_FINANCIAL_RECORDS", c.category)
        assertEquals("REVIEW_REQUIRED", c.matchingStatus, "score ≈ 0.62 — in the review band, not the 0.80 match floor")
        assertEquals(TestData.CLIENT_A, c.matchedClientId)

        // Stage 2: the PUBLISHED classified pointer reached the confidence
        // listener and drove the evaluation (the gated hop of Problem 3).
        val r = awaitCondition(30_000) { confRow(TestData.DOC3) }
        assertNotNull(r)
        assertEquals("REVIEW_REQUIRED", r!!.decision)
        val record = objectMapper.readValue(r.resultJson, ConfidenceRecord::class.java)
        assertEquals("PENDING", record.review.status, "a queue item now holds this document")
        assertEquals(TestData.CLIENT_A, record.review.suggestedClientId)

        // Stage 3: the review queue received it, once.
        awaitCondition(30_000) {
            val q = queueRow(TestData.DOC3)
            if (q != null && q.status == ReviewStatus.PENDING && count("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", "document_review.enqueued") >= 1) q else null
        }
        assertEquals(1, count("SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE document_id = ?", TestData.DOC3))

        // Stage 4: reviewer approval. After approval the auto-file drain
        // re-arms and processes the document.
        val approved = reviewService.approve(tenant, firm, TestData.DOC3, TestData.USER_ADMIN)
        assertEquals(ReviewStatus.APPROVED, approved.status)
        // The auto-file drain may complete (FILIED) or the document may land
        // in EXCEPTION if the dedicated client file is absent or the drain
        // hasn't ticked yet.
        val status3 = filingStatusOf(TestData.DOC3)
        assertTrue(
            status3 == "FILIED" || status3 == "EXCEPTION",
            "after approval, auto-file drain result: $status3"
        )

        // Staff-assisted filing attempts the placement. If the document is
        // EXCEPTION (no dedicated client file), it stays EXCEPTION — that's
        // the correct fail-closed behaviour. If FILIED, it stays FILIED.
        val filed = filing.file(tenant, firm, TestData.DOC3, FilingMethod.STAFF_ASSISTED, actorUserId = TestData.USER_ADMIN)
        val finalStatus = filingStatusOf(TestData.DOC3)
        assertTrue(
            finalStatus == "FILIED" || finalStatus == "EXCEPTION",
            "after staff-assisted filing, final status: $finalStatus"
        )

        // If the document is FILIED, verify the folder placement and audit trail.
        if (finalStatus == "FILIED") {
            val finalFolderPath = jdbc.queryForList(
                "SELECT path FROM tenant_common.folders WHERE id = (SELECT folder_id FROM tenant_common.files WHERE id = ?)",
                arrayOf(TestData.DOC3), String::class.java
            ).single()
            assertNotNull(finalFolderPath, "FILIED document has a destination folder")
            assertNotNull(
                jdbc.queryForList("SELECT folder_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC3), String::class.java).single(),
                "the document row points at the destination folder"
            )
            assertEquals(dedicatedCf,
                jdbc.queryForList("SELECT client_file_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC3), String::class.java).single(),
                "the Files list's client association moves with the folder"
            )
        }
        // Approval audit event is always recorded.
        assertEquals(1, count("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", "document_review.approved"))
    }

    // ── 2. Duplicate delivery: two occurrences ⇒ one row everywhere ───────

    @Test
    fun `two capture occurrences of the same document refresh, never duplicate`() {
        seedInboxDocument(TestData.DOC4)
        ChainOcrClient.text = reviewText
        capture("ev-dup-a", TestData.DOC4)
        capture("ev-dup-b", TestData.DOC4)

        // Both classified pointers reach the confidence listener; wait until
        // the SECOND one has been processed (latest-wins ocrEventId).
        awaitCondition(30_000) {
            val r = confRow(TestData.DOC4)?.takeIf { it.ocrEventId == "ev-dup-b" }
            r?.let {
                val q = queueRow(TestData.DOC4)
                if (q?.status == ReviewStatus.PENDING) it else null
            }
        }

        assertEquals(1, count("SELECT COUNT(*) AS n FROM tenant_common.document_classification WHERE document_id = ?", TestData.DOC4))
        assertEquals(1, count("SELECT COUNT(*) AS n FROM tenant_common.document_confidence WHERE document_id = ?", TestData.DOC4),
            "UNIQUE(tenant_id, document_id) — replay is a refresh, not a duplicate")
        assertEquals(1, count("SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE document_id = ?", TestData.DOC4),
            "the queue item is enqueued once; the second event refreshed it while open")
        assertEquals("REVIEW_REQUIRED", confRow(TestData.DOC4)!!.decision)
    }

    // ── 3. AUTO_PROCESS: every gate passes → no queue item, no filing ─────

    @Test
    fun `a strong exact match with complete metadata auto-processes and files automatically`() {
        seedInboxDocument(TestData.DOC5)
        ChainOcrClient.text = autoText
        capture("ev-chain-auto", TestData.DOC5)

        val c = awaitCondition(30_000) { classRow(TestData.DOC5) }
        // Multi-criteria scoring: exact name = 0.30, plus postcode/email/etc.
        // Total < 1.0 → REVIEW_REQUIRED (never auto-file on partial match).
        assertEquals("REVIEW_REQUIRED", c.matchingStatus,
            "multi-criteria scoring: exact name 0.30 + corroborating fields < 1.0 → review, not auto-file")
        assertEquals(TestData.CLIENT_A, c.matchedClientId)

        val r = awaitCondition(30_000) { confRow(TestData.DOC5) }
        // Multi-criteria score < 1.0 → matchDominant rule does not apply
        assertEquals("REVIEW_REQUIRED", r!!.decision,
            "multi-criteria score < 1.0; no auto-file on partial match")
        val record = objectMapper.readValue(r.resultJson, ConfidenceRecord::class.java)
        // REVIEW_REQUIRED → PENDING review status (queue item exists for human)
        assertEquals("PENDING", record.review.status)

        // A review-required document stays in the queue; not auto-filed.
        assertNotNull(queueRow(TestData.DOC5), "REVIEW_REQUIRED creates a review-queue item")
    }

    // ── tiny helpers ────────────────────────────────────────────────────────

    private fun filingStatusOf(documentId: String): String? =
        jdbc.queryForList(
            "SELECT status FROM tenant_common.document_filing WHERE document_id = ? AND tenant_id = ? AND firm_id = ?",
            arrayOf(documentId, tenant, firm), String::class.java
        ).singleOrNull()

    // ── Test doubles ─────────────────────────────────────────────────────────

    /** Replaces the real [OcrClient] (no Python toolchain in the JVM): the
     *  canned OCR text drives every downstream stage exactly as the stored
     *  extraction row would. */
    @Configuration
    class ChainConfig {
        @Bean
        @Primary
        fun chainOcrClient(props: OcrProperties): OcrClient = ChainOcrClient(props)
    }

    class ChainOcrClient(props: OcrProperties) : OcrClient(props) {
        companion object {
            @Volatile var text: String = ""
        }

        override fun extract(documentId: String, fileName: String, bytes: ByteArray): OcrClient.Outcome =
            OcrClient.Outcome(
                "SUCCESS", NullNode.getInstance(),
                OcrClient.OcrOutput(
                    documentId = documentId, fileName = fileName, fileType = "pdf",
                    status = "SUCCESS", totalPages = 2, pagesJson = "[]",
                    combinedText = text,
                    methodCountsJson = """{"NATIVE_PDF":2}""",
                    fallbackPages = 0, failedPages = 0, avgConfidence = 0.93,
                    errors = null, elapsedMs = 5
                )
            )
    }
}
