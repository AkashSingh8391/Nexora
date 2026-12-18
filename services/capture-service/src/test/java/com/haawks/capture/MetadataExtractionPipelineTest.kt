package com.haawks.capture

import com.haawks.capture.domain.MetadataExtractionStatus
import com.haawks.capture.event.OcrCompletedEvent
import com.haawks.capture.support.FakeDocumentStorage
import com.haawks.capture.support.TestData
import com.haawks.capture.store.DocumentMetadataStore
import com.haawks.shared.tenant.TenantContext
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
import java.time.Instant
import java.util.UUID

/**
 * The metadata-extraction pipeline against a real (H2) database + a fake
 * Wasabi, driving [OcrMetadataExtractionService.handle] directly (no broker —
 * the on-the-wire consumer path is covered by [OcrCompletedConsumerTest]):
 *
 *  - Successful extraction → EXTRACTED row, structured fields populated
 *  - Missing / non-owned document → terminal FAILED, fail-closed, no read
 *  - No text yet (non-text MIME / absent text) → PENDING, re-drainable
 *  - Idempotent re-OCR → one row, latest-wins, no duplicate
 *  - Tenant & firm isolation: a cross-tenant/cross-firm event never reads
 *    or writes another tenant's row
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class MetadataExtractionPipelineTest {

    @Autowired private lateinit var service: OcrMetadataExtractionService
    @Autowired private lateinit var store: DocumentMetadataStore
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: com.fasterxml.jackson.databind.ObjectMapper

    private val sampleText =
        "Company Name: ABC Limited\n" +
            "Registered Address: 1 High Street\n" +
            "London\n" +
            "W1 1AA\n" +
            "Date: 2026-11-15\n" +
            "Total Amount: £1,234.50\n" +
            "Currency: GBP\n" +
            "Contact: accounts@abc.co.uk"

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.files")
        fakeStorage.reset()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        fakeStorage.reset()
    }

    private fun ocrEvent(
        eventId: String = UUID.randomUUID().toString(),
        documentId: String = TestData.DOC,
        tenantId: String = TestData.TENANT,
        firmId: String = TestData.FIRM,
        text: String? = sampleText
    ) = OcrCompletedEvent(
        eventId = eventId,
        eventType = OcrCompletedEvent.EVENT_TYPE,
        tenantId = tenantId,
        firmId = firmId,
        documentId = documentId,
        clientFileId = TestData.CLIENT_FILE,
        text = text,
        ocr = com.haawks.capture.event.OcrProvenance(provider = "tesseract", pages = 1, confidence = 0.95),
        occurredAt = Instant.now()
    )

    private fun seedDocument(mime: String = "application/pdf", storageKey: String = TestData.STORAGE_KEY) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type) " +
                "VALUES (?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, storageKey, mime
        )
        fakeStorage.setResult(storageKey, sampleText.toByteArray(Charsets.UTF_8))
    }

    private fun row(documentId: String, tenant: String = TestData.TENANT, firm: String = TestData.FIRM): DocumentMetadataStore.MetadataRow? {
        TenantContext.set(tenant, firm)
        return try {
            store.byDocument(documentId, tenant, firm)
        } finally {
            TenantContext.clear()
        }
    }

    private fun rowCount(documentId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_metadata WHERE document_id = ?", documentId
        )["n"] as Number).toInt()

    // ── 1. Successful extraction ──────────────────────────────────────────

    @Test
    fun `an ocr event with text produces an EXTRACTED row with structured fields`() {
        seedDocument()
        val status = service.handle(ocrEvent(eventId = "md-1"))

        assertEquals(MetadataExtractionStatus.EXTRACTED, status)
        val r = row(TestData.DOC)!!
        assertEquals(MetadataExtractionStatus.EXTRACTED, r.status)
        assertEquals(1, rowCount(TestData.DOC))

        val meta = r.metadata(objectMapper)
        assertEquals("ABC Limited", meta!!.companyName)
        assertEquals("1234.50", meta.totalAmount)
        assertEquals("GBP", meta.currency)
        assertEquals("2026-11-15", meta.documentDate)
        assertEquals(listOf("accounts@abc.co.uk"), meta.emails)
        assertEquals("md-1", r.ocrEventId)
        assertNotNull(r.textSha256, "the text sha is recorded for the confidence stage")
    }

    // ── 2. Missing / non-owned document (fail-closed) ─────────────────────

    @Test
    fun `an event for a document with no files row is FAILED and fail-closed`() {
        val status = service.handle(ocrEvent(eventId = "md-missing", documentId = TestData.OTHER_DOC, text = sampleText))

        assertEquals(MetadataExtractionStatus.FAILED, status)
        val r = row(TestData.OTHER_DOC)!!
        assertEquals("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM", r.errors)
        // No metadata was written for the document; storage is never probed.
        assertNull(r.metadata(objectMapper)?.companyName, "a terminal failure stores no extracted fields")
        assertEquals(0, fakeStorage.fetchCalls.get(), "no storage read for a non-owned document")
    }

    @Test
    fun `a cross-firm event cannot read or write another firm's document`() {
        seedDocument()
        // Same tenant, different firm: the document row is firm-scoped, so
        // the ownership lookup finds nothing → fail-closed FAILED.
        val status = service.handle(
            ocrEvent(eventId = "md-xfirm", tenantId = TestData.TENANT, firmId = TestData.OTHER_FIRM, text = sampleText)
        )
        assertEquals(MetadataExtractionStatus.FAILED, status)
        // The row was written for the ACTING firm (fail-closed, no leak).
        val r = row(TestData.DOC, firm = TestData.OTHER_FIRM)!!
        assertEquals(TestData.OTHER_FIRM, r.firmId)
        assertEquals("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM", r.errors)
        // The original firm's row was NOT created.
        assertNull(row(TestData.DOC, firm = TestData.FIRM))
    }

    @Test
    fun `a cross-tenant event is refused at the store boundary (IllegalArgumentException)`() {
        seedDocument()
        // The event carries a tenant the acting context is not bound to. The
        // service binds TenantContext to event.tenantId, so the store's
        // require(bound == target) only fails if we drive it directly against
        // a mismatched bound tenant.
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            TenantContext.set(TestData.TENANT, TestData.FIRM)
            try {
                store.upsertExtraction(
                    documentId = TestData.DOC, tenantId = TestData.OTHER_TENANT, firmId = TestData.FIRM,
                    version = 1, clientFileId = null, ocrEventId = "md-xt",
                    status = MetadataExtractionStatus.EXTRACTED, errors = null,
                    metadataJson = "{}", provenanceJson = "{}", textSha256 = null
                )
            } finally {
                TenantContext.clear()
            }
        }
        assertTrue(ex.message!!.contains("refusing"))
    }

    // ── 3. No text yet → PENDING, re-drainable ─────────────────────────────

    @Test
    fun `a non-text document with no event text is parked as PENDING`() {
        seedDocument(mime = "application/pdf")
        val status = service.handle(ocrEvent(eventId = "md-pending", text = null))

        assertEquals(MetadataExtractionStatus.PENDING, status)
        val r = row(TestData.DOC)!!
        assertEquals(MetadataExtractionStatus.PENDING, r.status)
        assertNull(r.metadata(objectMapper)?.companyName, "no fields are written while PENDING")
        // PENDING rows are the drain target.
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            assertEquals(TestData.DOC, store.oldestPending(TestData.FIRM))
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `a text document with no event text falls back to the plain-text provider`() {
        seedDocument(mime = "text/plain")
        val status = service.handle(ocrEvent(eventId = "md-plain", text = null))

        assertEquals(MetadataExtractionStatus.EXTRACTED, status)
        val r = row(TestData.DOC)!!
        assertEquals("ABC Limited", r.metadata(objectMapper)!!.companyName)
        assertEquals(1, fakeStorage.fetchCalls.get(), "the provider read the object exactly once")
    }

    // ── 4. Idempotent re-OCR → one row, latest-wins ────────────────────────

    @Test
    fun `re-ocr of the same document refreshes the row rather than duplicating`() {
        seedDocument()
        val first = ocrEvent(eventId = "md-re-1")
        val secondText = "Company Name: ABC Renewed Ltd\nDate: 2027-01-01"
        val second = ocrEvent(eventId = "md-re-2", text = secondText)

        service.handle(first)
        service.handle(second)

        assertEquals(1, rowCount(TestData.DOC), "idempotent: one metadata row per document")
        val r = row(TestData.DOC)!!
        assertEquals("md-re-2", r.ocrEventId, "latest-wins")
        assertEquals("ABC Renewed Ltd", r.metadata(objectMapper)!!.companyName, "the newer text won")
    }
}
