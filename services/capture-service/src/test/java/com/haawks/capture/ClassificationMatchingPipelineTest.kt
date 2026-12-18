package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.classification.ClassificationStatus
import com.haawks.capture.domain.DocumentMetadata
import com.haawks.capture.domain.ExtractionProvenance
import com.haawks.capture.domain.MetadataExtractionStatus
import com.haawks.capture.event.OcrCompletedEvent
import com.haawks.capture.matching.ClientRecordRepositoryJdbc
import com.haawks.capture.support.FakeDocumentStorage
import com.haawks.capture.support.TestData
import com.haawks.capture.store.DocumentClassificationStore
import com.haawks.capture.store.DocumentMetadataStore
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant

/**
 * The combined classification + client-matching pipeline against a real (H2)
 * DB + fake Wasabi, driving [ClassificationMatchingService.handle] directly
 * (no broker — the on-the-wire path runs through the same `handle`).
 *
 * Covers §8 "Integration Tests" + §7/§8 security:
 *  - OCR output consumed → classified → matched → combined result persisted
 *  - Metadata consumed (a persisted EXTRACTED row is the matching source)
 *  - Idempotent re-processing (replay refreshes the one row, no duplicate)
 *  - AMBIGUOUS / UNMATCHED outcomes persist with no arbitrary winner
 *  - Fail-closed for a document not owned by the firm
 *  - Cross-tenant writes refused at the store boundary; the client repo is
 *    firm/tenant-scoped (another tenant's same-named client is invisible)
 *  - The owning client file anchors matching through the pipeline
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class ClassificationMatchingPipelineTest {

    @Autowired private lateinit var service: ClassificationMatchingService
    @Autowired private lateinit var classStore: DocumentClassificationStore
    @Autowired private lateinit var metaStore: DocumentMetadataStore
    @Autowired private lateinit var clientRepo: ClientRecordRepositoryJdbc
    @Autowired private lateinit var storage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper

    private val statementText =
        "Bank Statement\n" +
            "Company Name: ABC Limited\n" +
            "Registered Address: 1 High Street\nLondon\nW1A 1AA\n" +
            "Account Number 12345678\n" +
            "Opening Balance 1200.00\nClosing Balance 2400.00\n" +
            "Transaction list for the month\n" +
            "Contact: accounts@abc.co.uk"

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.files")
        storage.reset()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        storage.reset()
    }

    private fun seedDocument(mime: String = "application/pdf") {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type) " +
                "VALUES (?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY, mime
        )
        storage.setResult(TestData.STORAGE_KEY, statementText.toByteArray(Charsets.UTF_8))
    }

    private fun seedClient(
        id: String, name: String,
        tenant: String = TestData.TENANT, firm: String = TestData.FIRM,
        postcode: String? = "W1A 1AA", emails: String = "{'accounts@abc.co.uk'}",
        reg: String? = null, ref: String? = null
    ) {
        // reg/ref live in `clients.metadata` JSON (V21 shape — no dedicated
        // columns in core-app), exactly as the production repo reads them.
        val parts = buildList {
            reg?.let { add("\"registration_number\":\"$it\"") }
            ref?.let { add("\"client_reference\":\"$it\"") }
        }
        val metadata = if (parts.isEmpty()) "{}" else "{ ${parts.joinToString(",")} }"
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?,?,?,?,?,?,?)",
            id, tenant, firm, name, emails, postcode, metadata
        )
    }

    private fun seedClientFile(clientId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.client_files (id, tenant_id, firm_id, client_id) VALUES (?,?,?,?)",
            TestData.CLIENT_FILE, TestData.TENANT, TestData.FIRM, clientId
        )
    }

    private fun ocrEvent(
        eventId: String = "cls-1",
        text: String? = statementText,
        clientFileId: String? = null,
        documentId: String = TestData.DOC,
        firmId: String = TestData.FIRM
    ) = OcrCompletedEvent(
        eventId = eventId,
        eventType = OcrCompletedEvent.EVENT_TYPE,
        tenantId = TestData.TENANT,
        firmId = firmId,
        documentId = documentId,
        clientFileId = clientFileId,
        text = text,
        occurredAt = Instant.now()
    )

    private fun row(
        documentId: String,
        tenant: String = TestData.TENANT,
        firm: String = TestData.FIRM
    ): DocumentClassificationStore.ClassificationRow? {
        TenantContext.set(tenant, firm)
        return try {
            classStore.byDocument(documentId, tenant, firm)
        } finally {
            TenantContext.clear()
        }
    }

    // ── 1. OCR output consumed → classified + matched + persisted ─────────

    @Test
    fun `an ocr event is classified, matched to a client and the combined result is persisted`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")

        val r = service.handle(ocrEvent())
        assertEquals(ClassificationStatus.CLASSIFIED.name, r.classificationStatus)

        val row = row(TestData.DOC)!!
        assertEquals("BANK_STATEMENT", row.documentType)
        assertEquals("SOURCE_FINANCIAL_RECORDS", row.category, "type→category mapping")
        // Multi-criteria: exact companyName = 0.30, postcode = 0.10, email = 0.15
        // Total 0.55 < 1.0 → REVIEW_REQUIRED (no auto-file on partial match)
        assertEquals("REVIEW_REQUIRED", row.matchingStatus,
            "the extracted company name matches but score < 1.0 auto-file threshold")
        assertEquals(TestData.CLIENT_A, row.matchedClientId)
        assertEquals(1, jdbc.countFor(TestData.DOC), "one classification row per document")
        val record = objectMapper.readValue(row.resultJson, ClassificationRecord::class.java)
        assertEquals("BANK_STATEMENT", record.classification.documentType?.name)
        assertEquals("REVIEW_REQUIRED", record.clientMatching.status.name)
        assertEquals(TestData.CLIENT_A, record.clientMatching.candidate?.id)
        assertEquals("ABC Limited", record.clientName)
        assertTrue(record.clientMatching.matchedFields.contains("clientName"),
            "companyName from extraction fires the name criterion")
    }

    // ── 2. Metadata is consumed (persisted EXTRACTED row is the source) ──

    @Test
    fun `a persisted EXTRACTED metadata row is the matching source when no OCR text is available`() {
        seedDocument()
        storage.setResult(TestData.STORAGE_KEY, null) // no text from storage
        seedClient(TestData.CLIENT_A, "ABC Limited", reg = "000456789")
        val meta = DocumentMetadata(companyName = "ABC Limited", companyRegistrationNumber = "000456789")
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            metaStore.upsertExtraction(
                documentId = TestData.DOC, tenantId = TestData.TENANT, firmId = TestData.FIRM,
                version = 1, clientFileId = TestData.CLIENT_FILE, ocrEventId = "meta-x",
                status = MetadataExtractionStatus.EXTRACTED, errors = null,
                metadataJson = objectMapper.writeValueAsString(meta),
                provenanceJson = objectMapper.writeValueAsString(ExtractionProvenance()),
                textSha256 = "sha"
            )
        } finally {
            TenantContext.clear()
        }

        service.handle(ocrEvent(eventId = "cls-2", text = null))

        val r = row(TestData.DOC)!!
        // Multi-criteria: companyName 0.30 + reg number 0.25 = 0.55 < 1.0
        assertEquals("REVIEW_REQUIRED", r.matchingStatus)
        assertEquals(TestData.CLIENT_A, r.matchedClientId)
    }

    // ── 3. Idempotent re-processing (no duplicate result) ────────────────

    @Test
    fun `re-processing the same document refreshes the row, not duplicates it`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        service.handle(ocrEvent(eventId = "cls-re-1"))
        service.handle(ocrEvent(eventId = "cls-re-2"))

        assertEquals(1, jdbc.countFor(TestData.DOC), "idempotent: one classification row per document")
        val r = row(TestData.DOC)!!
        assertEquals("cls-re-2", r.ocrEventId, "latest-wins")
    }

    // ── 4. Ambiguous + unmatched outcomes persist correctly ───────────────

    @Test
    fun `two clients claiming the same name persist as AMBIGUOUS with no winner`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "ABC Limited") // duplicate name in the firm
        val r = service.handle(ocrEvent(eventId = "cls-amb"))
        assertEquals("AMBIGUOUS", r.matchingStatus)
        assertNull(r.matchedClientId, "no arbitrary winner is picked")
    }

    @Test
    fun `no matching client persists as UNMATCHED`() {
        // The client's NAME is unrelated to the statement, and (unlike the
        // default seed) it carries NO agreeing postcode/email either — so it
        // is not a viable candidate and the document is UNMATCHED.
        seedDocument()
        seedClient(TestData.CLIENT_A, "Unrelated Firm Ltd", postcode = null, emails = "{}")
        val r = service.handle(ocrEvent(eventId = "cls-unm"))
        assertEquals("UNMATCHED", r.matchingStatus)
        assertNull(r.matchedClientId)
    }

    @Test
    fun `a client whose contact details match but whose name does not is a REVIEW candidate, not discarded`() {
        // The default seed client "Unrelated Firm Ltd" carries the statement's
        // postcode + email. Its name is unrelated, but the viable filter
        // (agreeing contact signal) keeps it as a human-review candidate
        // instead of silently dropping it to UNMATCHED — the correctness-first
        // posture (§6 "never discard a usable signal").
        seedDocument()
        seedClient(TestData.CLIENT_A, "Unrelated Firm Ltd")
        val r = service.handle(ocrEvent(eventId = "cls-unm-contact"))
        assertEquals("REVIEW_REQUIRED", r.matchingStatus)
        assertEquals(TestData.CLIENT_A, r.matchedClientId)
    }

    // ── 5. Security: fail-closed for a non-owned document ────────────────

    @Test
    fun `a document not owned by the firm fails closed with no classification`() {
        seedDocument() // files row exists for TestData.DOC, not OTHER_DOC
        val r = service.handle(ocrEvent(eventId = "cls-missing", documentId = TestData.OTHER_DOC))
        assertEquals(ClassificationStatus.UNCLASSIFIED.name, r.classificationStatus)
        assertEquals("UNMATCHED", r.matchingStatus, "no client lookup is performed (fail-closed)")
        assertEquals("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM", r.errors)
        assertEquals(0, storage.fetchCalls.get(), "storage is never probed for a non-owned document")
    }

    @Test
    fun `a cross-firm event cannot read or write another firm's classification`() {
        seedDocument()
        val r = service.handle(ocrEvent(eventId = "cls-xfirm", firmId = TestData.OTHER_FIRM))
        // Fail-closed: the ownership lookup is firm-scoped → terminal row
        // written for the ACTING firm, not the document's firm.
        assertEquals("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM", r.errors)
        val xRow = row(TestData.DOC, firm = TestData.OTHER_FIRM)!!
        assertEquals(TestData.OTHER_FIRM, xRow.firmId)
        assertNull(row(TestData.DOC, firm = TestData.FIRM), "the owning firm's row was not created")
    }

    // ── 6. Cross-tenant / firm-scoped client reads ───────────────────────

    @Test
    fun `the classification store refuses a cross-tenant write`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        service.handle(ocrEvent(eventId = "cls-ct"))

        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            TenantContext.set(TestData.TENANT, TestData.FIRM)
            try {
                classStore.upsert(
                    documentId = TestData.DOC, tenantId = TestData.OTHER_TENANT, firmId = TestData.FIRM,
                    ocrEventId = "x", documentType = null, category = null,
                    classificationStatus = "UNCLASSIFIED", classificationConfidence = 0.0,
                    matchingStatus = "UNMATCHED", matchedClientId = null, matchingConfidence = 0.0,
                    resultJson = "{}", documentExcerpt = null, errors = null
                )
            } finally {
                TenantContext.clear()
            }
        }
        assertTrue(ex.message!!.contains("refusing"))
        // The cross-tenant row was NOT created.
        val cross = jdbc.countForTenant(TestData.OTHER_TENANT)
        assertEquals(0, cross)
    }

    @Test
    fun `the client repository is tenant- and firm-scoped — other tenants are invisible`() {
        seedClient(TestData.CLIENT_A, "ABC Limited", tenant = TestData.TENANT)
        // A same-NAMED client in a DIFFERENT tenant must not be returned to
        // our tenant's matching candidates (WHERE-clause scoping here; RLS is
        // the independent second layer on PostgreSQL).
        seedClient(TestData.CLIENT_B, "ABC Limited", tenant = TestData.OTHER_TENANT, emails = "{'x@y.co'}")

        TenantContext.set(TestData.TENANT, TestData.FIRM)
        val seen = try {
            clientRepo.clientsForFirm(TestData.FIRM).map { it.id }
        } finally {
            TenantContext.clear()
        }
        assertEquals(
            listOf(TestData.CLIENT_A), seen,
            "the other tenant's same-named client is scoped out of our candidates"
        )
    }

    // ── 7. Owning client file anchors matching through the pipeline ──────

    @Test
    fun `an owning client file anchors the match to its owner`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Ltd", postcode = "SW1A 1AA")  // different postcode
        seedClientFile(TestData.CLIENT_A)

        val r = service.handle(
            ocrEvent(
                eventId = "cls-own",
                clientFileId = TestData.CLIENT_FILE,
                text = "Bank Statement\nCompany Name: ABC Ltd\nW1A 1AA\n" +
                    "Opening Balance 1200.00\nClosing Balance 2400.00\nTransaction list"
            )
        )
        // Multi-criteria: name 0.30 (namesEqual "ABC Ltd"="ABC Limited") +
        // fileId 0.20 + postcode 0.10 = 0.60 → REVIEW_REQUIRED (C2's postcode
        // "SW1A 1AA" doesn't match the doc's "W1A 1AA", so no conflict).
        assertEquals("REVIEW_REQUIRED", r.matchingStatus)
        assertEquals(TestData.CLIENT_A, r.matchedClientId, "the file's owner is the single candidate")
        val record = objectMapper.readValue(row(TestData.DOC)!!.resultJson, ClassificationRecord::class.java)
        assertTrue(
            record.clientMatching.matchedFields.contains("clientFileId"),
            "the owning client file is recorded as matched evidence"
        )
    }

    @Test
    fun `an owning file conflicts with an exact identifier for another client → AMBIGUOUS`() {
        seedDocument()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Ltd", reg = "99990000")
        seedClientFile(TestData.CLIENT_A)

        val r = service.handle(
            ocrEvent(
                eventId = "cls-own-conflict",
                clientFileId = TestData.CLIENT_FILE,
                text = "Bank Statement\nCompany Name: ABC Limited\nCompany Reg No: 99990000\n" +
                    "W1A 1AA\nOpening Balance 1200.00\nClosing Balance 2400.00\nTransaction list"
            )
        )
        assertEquals("AMBIGUOUS", r.matchingStatus)
        assertNull(r.matchedClientId)
        val record = objectMapper.readValue(row(TestData.DOC)!!.resultJson, ClassificationRecord::class.java)
        assertEquals(2, record.clientMatching.candidates.size, "both candidates are stored for review")
        assertTrue(record.clientMatching.reasons.first().contains("CONFLICTING_EVIDENCE"))
    }

    @Test
    fun `the client repository is fail-closed with no bound tenant`() {
        seedClient(TestData.CLIENT_A, "ABC Limited")
        TenantContext.clear()
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            clientRepo.clientsForFirm(TestData.FIRM)
        }
        assertTrue(ex.message!!.contains("refusing"))
    }

    // ── tiny JDBC helpers (raw, unscoped — tenant assertions are explicit) ─

    private fun JdbcTemplate.countFor(documentId: String): Int =
        (queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_classification WHERE document_id = ?", documentId
        )["n"] as Number).toInt()

    private fun JdbcTemplate.countForTenant(tenantId: String): Int =
        (queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_classification WHERE tenant_id = ?", tenantId
        )["n"] as Number).toInt()
}
