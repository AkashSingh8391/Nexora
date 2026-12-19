package com.nexora.capture

import com.fasterxml.jackson.databind.node.NullNode
import com.nexora.capture.config.OcrProperties
import com.nexora.capture.domain.ProcessingStatus
import com.nexora.capture.event.DocumentCapturedEvent
import com.nexora.capture.ocr.OcrClient
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.store.ExtractionResultStore
import com.nexora.capture.store.ProcessingJob
import com.nexora.capture.store.ProcessingJobStore
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant

/**
 * Full pipeline WITH OCR enabled: a DOCUMENT_CAPTURED event flows through
 * dedupe → claim → fetch (fake Wasabi) → sha → the OCR step (a fake
 * [OcrClient] standing in for the Python toolchain) → result stored in
 * `tenant_common.extraction_results` (V2) → PROCESSED.
 *
 * The fake client proves the WIRING (which is what this test is about);
 * the real toolchain is exercised by the Python suite + Docker image.
 */
@SpringBootTest(
    classes = [CaptureServiceApplication::class, OcrPipelineIntegrationTest.OcrTestClientConfig::class],
    properties = [
        "spring.profiles.active=test",
        "nexora.ocr.enabled=true"
    ]
)
class OcrPipelineIntegrationTest {

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var extractionStore: ExtractionResultStore
    @Autowired private lateinit var jobStore: ProcessingJobStore
    @Autowired private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.extraction_results")
        jdbc.update("DELETE FROM tenant_common.files")
        fakeStorage.reset()
        OcrTestClient.state = StubState.Success
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        fakeStorage.reset()
        OcrTestClient.state = StubState.Success
    }

    private fun event(eventId: String, doc: String = TestData.DOC) = DocumentCapturedEvent(
        eventId = eventId,
        eventType = DocumentCapturedEvent.EVENT_TYPE,
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = doc,
        clientFileId = TestData.CLIENT_FILE,
        occurredAt = Instant.now()
    )

    private fun seedDocument(fileName: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, filename) " +
                "VALUES (?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE,
            TestData.STORAGE_KEY, fileName
        )
    }

    private fun jobRow(eventId: String): ProcessingJob? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            jobStore.byTenantAndEvent(TestData.TENANT, eventId)
        } finally {
            TenantContext.clear()
        }
    }

    private fun storedResult(eventId: String): ExtractionResultStore.ExtractionRow? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            extractionStore.byEvent(eventId)
        } finally {
            TenantContext.clear()
        }
    }

    // ── Happy path: OCR runs, the result is stored, the job completes ──────

    @Test
    fun `a captured document is extracted and the structured result is stored`() {
        seedDocument("contract.pdf")
        fakeStorage.setResult(TestData.STORAGE_KEY, "%PDF-1.7 contract".toByteArray())

        service.handle(event("ev-ocr-ok"))

        val j = jobRow("ev-ocr-ok")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)

        val row = storedResult("ev-ocr-ok")!!
        assertEquals("SUCCESS", row.status)
        assertEquals(10, row.totalPages)
        assertEquals("""{"NATIVE_PDF":10}""", row.methodCountsJson, "the method counts are stored as-is")
        assertEquals("line one\nline two", row.combinedText)
    }

    // ── Terminal OCR failure: the job FAILS, never PROCESSED ───────────────

    @Test
    fun `a terminal OCR failure fails the job without a PROCESSED transition`() {
        seedDocument("opaque.bin")
        fakeStorage.setResult(TestData.STORAGE_KEY, "opaque".toByteArray())
        OcrTestClient.state = StubState.Failed

        service.handle(event("ev-ocr-terminal"))

        val j = jobRow("ev-ocr-terminal")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("OCR_FAILED"))
        val row = storedResult("ev-ocr-terminal")
        assertEquals("FAILED", row?.status, "a FAILED extraction is still recorded as an audit row (V2 schema carries the FAILED status)")
    }

    // ── Unavailable toolchain: RETRYABLE — the job re-queues, not terminal ──

    @Test
    fun `an unavailable OCR toolchain re-queues the job for retry`() {
        seedDocument("scan.pdf")
        fakeStorage.setResult(TestData.STORAGE_KEY, "doc".toByteArray())
        OcrTestClient.state = StubState.Unavailable

        service.handle(event("ev-ocr-unavail"))

        val j = jobRow("ev-ocr-unavail")!!
        assertEquals(ProcessingStatus.QUEUED, j.status, "an unavailable toolchain is retryable, not terminal")
        assertEquals(1, j.retries)
        assertTrue(j.lastError!!.startsWith("OCR_UNAVAILABLE"))
    }

    // ── Idempotency: a job whose result is stored never re-runs OCR ─────────

    @Test
    fun `a re-processed job with a stored result skips the OCR call`() {
        seedDocument("once.pdf")
        fakeStorage.setResult(TestData.STORAGE_KEY, "once".toByteArray())

        // Seed a stored result for a fresh (QUEUED) job row.
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            jobStore.insertIfAbsent(
                eventId = "ev-ocr-idem", tenantId = TestData.TENANT, firmId = TestData.FIRM,
                documentId = TestData.DOC, clientFileId = TestData.CLIENT_FILE, enqueuedAt = Instant.now()
            )
            extractionStore.store(
                "ev-ocr-idem",
                ExtractionResultStore.OcrExtractionRecord(
                    documentId = TestData.DOC, status = "SUCCESS", fileType = "pdf",
                    totalPages = 1, failedPages = 0, fallbackPages = 0, avgConfidence = null,
                    pagesJson = "[]", combinedText = "seeded", methodCountsJson = "{}",
                    elapsedMs = 1, lastError = null
                )
            )
        } finally {
            TenantContext.clear()
        }

        // Drive the claim + processJob path: the idempotency check must see
        // the stored row and skip the (now failing) OCR call.
        OcrTestClient.state = StubState.Unavailable
        val claimed = drainJob("ev-ocr-idem")
        assertNotNull(claimed)

        val j = jobRow("ev-ocr-idem")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status, "the idempotent path still completes the job")
    }

    /** Claim + process one job, under its tenant context (the drain shape). */
    private fun drainJob(eventId: String): ProcessingJob? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            val job = jobStore.byTenantAndEvent(TestData.TENANT, eventId) ?: return null
            val claimed = jobStore.claimJob(eventId)
            if (claimed != null) service.processJob(claimed)
            return claimed
        } finally {
            TenantContext.clear()
        }
    }

    /** The canned outcome the [OcrTestClient] returns. */
    enum class StubState { Success, Failed, Unavailable }

    /**
     * Inner static configuration: replaces the real [OcrClient] bean in the
     * test context (Spring Boot registers inner @Configuration classes of a
     * @SpringBootTest automatically).
     */
    @Configuration
    class OcrTestClientConfig {
        @Bean
        @Primary
        fun ocrTestClient(props: OcrProperties): OcrClient = OcrTestClient(props)
    }

    /** [OcrClient] stub for pipeline tests — no Python involved. */
    class OcrTestClient(props: OcrProperties) : OcrClient(props) {
        companion object {
            @Volatile var state: StubState = StubState.Success
        }

        override fun extract(documentId: String, fileName: String, bytes: ByteArray): OcrClient.Outcome? =
            when (state) {
                StubState.Unavailable -> null
                StubState.Failed -> OcrClient.Outcome(
                    "FAILED",
                    NullNode.getInstance(),
                    OcrClient.OcrOutput(
                        documentId = documentId, fileName = fileName, fileType = null,
                        status = "FAILED", totalPages = 0, pagesJson = "[]", combinedText = null,
                        methodCountsJson = "{}", fallbackPages = 0, failedPages = 0,
                        avgConfidence = null, errors = "[\"cannot extract\"]", elapsedMs = 1
                    )
                )
                StubState.Success -> OcrClient.Outcome(
                    "SUCCESS",
                    NullNode.getInstance(),
                    OcrClient.OcrOutput(
                        documentId = documentId, fileName = fileName, fileType = "pdf",
                        status = "SUCCESS", totalPages = 10, pagesJson = "[]",
                        combinedText = "line one\nline two",
                        methodCountsJson = """{"NATIVE_PDF":10}""",
                        fallbackPages = 0, failedPages = 0, avgConfidence = 0.97,
                        errors = null, elapsedMs = 5
                    )
                )
            }
    }
}
