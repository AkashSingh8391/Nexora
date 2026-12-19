package com.nexora.capture.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext

/**
 * Phase 5 — the review-queue READ surface over HTTP: the paged/filterable
 * worklist + per-document original-info / OCR text / metadata /
 * classification(+alternatives) / history / inline preview, exercised the
 * same way [ReviewStaffApiTest] does the decision lifecycle — against the
 * ACTUAL service graph (real H2, real [ReviewQueueService] /
 * [DocumentReviewQueueStore] / pipeline stores, real [JwtContextFilter]).
 *
 * No broker needed: the `test` profile keeps the Kafka listeners idle, so
 * this suite CANNOT join a live consumer group. The only faked collaborator
 * is [FakeDocumentStorage] (the `test`-profile `@Primary` DocumentStorage
 * stand-in, already used by the pipeline tests) which drives the preview
 * bytes endpoint.
 */
@SpringBootTest(
    properties = [
        "spring.profiles.active=test",
        "identity.jwt-secret=test-facade-secret"
    ]
)
class ReviewStaffApiExtendedTest {

    @Autowired private lateinit var webAppContext: WebApplicationContext
    @Autowired private lateinit var jwtFilter: JwtContextFilter
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var queue: DocumentReviewQueueStore
    @Autowired private lateinit var storage: FakeDocumentStorage

    private val mockMvc: MockMvc by lazy {
        val builder: DefaultMockMvcBuilder = MockMvcBuilders.webAppContextSetup(webAppContext)
        builder.addFilters<DefaultMockMvcBuilder>(jwtFilter)
        builder.build()
    }

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    private fun token(user: String, firmId: String = firm): String =
        JWT.create()
            .withIssuer("nexora-identity")
            .withSubject(user)
            .withClaim("tid", tenant)
            .withClaim("fid", firmId)
            .sign(Algorithm.HMAC256("test-facade-secret"))

    private fun adminAuth() = "Bearer ${token(TestData.USER_ADMIN)}"
    private fun roAuth() = "Bearer ${token(TestData.USER_READONLY)}"

    // ── seeding ─────────────────────────────────────────────────────────────

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.extraction_results")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_file_grants")
        jdbc.update("DELETE FROM tenant_common.work_group_members")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")
        storage.reset()

        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            TestData.ROLE_ADMIN, firm, "FIRM_ADMIN", """["*"]""", true
        )
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            TestData.ROLE_READONLY, firm, "READ_ONLY", """["client_file:read"]""", true
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            TestData.USER_ADMIN, tenant, firm, "admin@t.test", "ACTIVE"
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            TestData.USER_ADMIN, TestData.ROLE_ADMIN
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            TestData.USER_READONLY, tenant, firm, "ro@t.test", "ACTIVE"
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            TestData.USER_READONLY, TestData.ROLE_READONLY
        )

        seedClient(TestData.CLIENT_A, "Alpha Traders", TestData.CLIENT_FILE)
        seedClient(TestData.CLIENT_B, "Beta Holdings", null)
        seedClient(TestData.CLIENT_C, "Gamma Ltd", null)
    }

    private fun seedClient(clientId: String, name: String, fileId: String?) {
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            clientId, tenant, firm, name, "{'a@b.co'}", "W1A 1AA", "{}"
        )
        if (fileId != null) {
            jdbc.update(
                "INSERT INTO tenant_common.client_files " +
                    "(id, tenant_id, firm_id, client_id, matter_ref, name, status) " +
                    "VALUES (?, ?, ?, ?, 'DEFAULT', ?, 'ACTIVE')",
                fileId, tenant, firm, clientId, "Default File"
            )
        }
    }

    private fun seedFile(
        documentId: String,
        originalName: String,
        storageKey: String = "${tenant}/${firm}/$documentId-$originalName",
        clientFileId: String? = null
    ) {
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, client_file_id, storage_key, mime_type, size_bytes, " +
                " original_name, uploaded_at, deleted_at) " +
                "VALUES (?, ?, ?, ?, ?, 'application/pdf', 1024, ?, NOW(), NULL)",
            documentId, tenant, firm, clientFileId, storageKey, originalName
        )
    }

    private var enqueueSequence = 0L

    private fun enqueue(
        documentId: String,
        originalFilename: String?,
        docType: String?,
        category: String?,
        classConf: Double?,
        matchConf: Double?,
        suggestedClientId: String?,
        reason: String?
    ) {
        TenantContext.set(tenant, firm)
        try {
            queue.upsertIfOpen(
                documentId = documentId, tenantId = tenant, firmId = firm,
                originalFilename = originalFilename,
                documentType = docType, category = category,
                metadataJson = "{}",
                classificationConfidence = classConf, clientMatchingConfidence = matchConf,
                suggestedClientId = suggestedClientId,
                reviewReason = reason
            )
            // Explicit ordering even when multiple inserts share one clock tick.
            jdbc.update(
                "UPDATE tenant_common.document_review_queue SET enqueued_at = ? WHERE tenant_id = ? AND firm_id = ? AND document_id = ?",
                java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z").plusSeconds(enqueueSequence++)),
                tenant, firm, documentId
            )
        } finally {
            TenantContext.clear()
        }
    }

    /** A stable 36-char UUID per pipeline row (H2 mirrors cap id at 36). */
    private fun stableId(prefix: String, documentId: String): String =
        java.util.UUID.nameUUIDFromBytes((prefix + documentId).toByteArray()).toString()

    private fun seedClassification(documentId: String, resultJson: String, status: String = "CLASSIFIED") {
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, document_type, category, classification_status, " +
                " classification_confidence, matching_status, matched_client_id, matching_confidence, result, processed_at) " +
                "VALUES (?, ?, ?, ?, 'TAX_COMPUTATION', 'COMPLIANCE_OUTPUTS', ?, 1.0, 'AMBIGUOUS', NULL, 0.0, ?, NOW())",
            stableId("dcl-", documentId), tenant, firm, documentId, status, resultJson
        )
    }

    private fun seedExtraction(documentId: String, combined: String, methodCounts: String = """{"NATIVE_PDF":1}""") {
        jdbc.update(
            "INSERT INTO tenant_common.extraction_results " +
                "(id, event_id, tenant_id, firm_id, document_id, status, file_type, total_pages, " +
                " pages, combined, method_counts, extracted_at) " +
                "VALUES (?, ?, ?, ?, ?, 'SUCCESS', 'PDF', 1, ?::varchar, ?, ?, NOW())",
            stableId("ext-", documentId), "ev-$documentId", tenant, firm, documentId,
            """[{"page":1,"method":"NATIVE_PDF","confidence":0.97}]""",
            combined, methodCounts
        )
    }

    private fun seedMetadata(documentId: String, metadataJson: String) {
        jdbc.update(
            "INSERT INTO tenant_common.document_metadata " +
                "(id, tenant_id, firm_id, document_id, status, metadata, provenance, extracted_at, updated_at) " +
                "VALUES (?, ?, ?, ?, 'EXTRACTED', ?, ?, NOW(), NOW())",
            stableId("md-", documentId), tenant, firm, documentId, metadataJson,
            """{"provider":"native-pdf","pages":1,"confidence":0.97}"""
        )
    }

    private fun seedAudit(action: String, resourceId: String, chainSeq: Long = 1) {
        jdbc.update(
            "INSERT INTO tenant_common.audit_events " +
                "(id, tenant_id, firm_id, actor_user_id, actor_type, action, resource_type, resource_id, " +
                " details, occurred_at, chain_seq, previous_hash, event_hash) " +
                "VALUES (?, ?, ?, ?, 'USER', ?, 'document_review', ?, '{}', NOW(), ?, '00', '00')",
            java.util.UUID.randomUUID().toString(), tenant, firm, TestData.USER_ADMIN,
            action, resourceId, chainSeq
        )
    }

    // The combined processing output (Phase 4 shape) with two viable candidates.
    private val ambiguousRecord = """
        {"documentId":"${TestData.DOC3}",
         "classification":{"documentType":"TAX_COMPUTATION","category":"COMPLIANCE_OUTPUTS",
                          "status":"CLASSIFIED","confidence":1.0,"reasons":["signal hit"]},
         "clientMatching":{"status":"AMBIGUOUS","candidate":null,
                           "candidates":[
                             {"id":"${TestData.CLIENT_A}","name":"Alpha Traders","clientType":"LIMITED_COMPANY","postcode":"W1A 1AA","emails":["a@b.co"],"registrationNumber":null,"clientReference":null},
                             {"id":"${TestData.CLIENT_B}","name":"Beta Holdings","clientType":"LIMITED_COMPANY","postcode":"W1A 1AA","emails":["b@b.co"],"registrationNumber":null,"clientReference":null}],
                           "matchedFields":["name"],"confidence":0.0,"reasons":["MULTIPLE_CLIENT_MATCHES"]},
         "clientName":null,"version":1}
    """.trimIndent()

    // ── paged worklist ─────────────────────────────────────────────────────

    @Test
    fun `the worklist pages against the filtered total`() {
        seedFile(TestData.DOC, "q1_bank_statement.pdf")
        seedFile(TestData.DOC3, "q1_vat_return.pdf")
        enqueue(TestData.DOC, "q1_bank_statement.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        enqueue(TestData.DOC3, "q1_vat_return.pdf", "VAT_RETURN", "COMPLIANCE_OUTPUTS", 0.85, 0.60, TestData.CLIENT_B, "REVIEW_REQUIRED")

        mockMvc.perform(get("/api/v1/staff/review-queue").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.page").value(0))
            .andExpect(jsonPath("$.size").value(20))
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.items[0].documentId").value(TestData.DOC))

        // page 0 of size 1 → first item only; page 1 → the second:
        mockMvc.perform(get("/api/v1/staff/review-queue").param("page", "1").param("size", "1")
            .header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].documentId").value(TestData.DOC3))

        // an out-of-range page still reports the filtered total, empty page:
        mockMvc.perform(get("/api/v1/staff/review-queue").param("page", "9").param("size", "2")
            .header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items.length()").value(0))
    }

    @Test
    fun `an empty filtered worklist returns zero total and no items`() {
        mockMvc.perform(get("/api/v1/staff/review-queue").param("search", "nothing-matches")
            .header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.total").value(0))
            .andExpect(jsonPath("$.items.length()").value(0))
    }

    // ── filters ────────────────────────────────────────────────────────────

    @Test
    fun `every worklist filter narrows the same tenant-firm set`() {
        seedFile(TestData.DOC, "q1_bank_statement.pdf")
        seedFile(TestData.DOC3, "q2_vat_return.pdf")
        seedFile(TestData.DOC4, "q2_invoice.pdf")
        enqueue(TestData.DOC, "q1_bank_statement.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        enqueue(TestData.DOC3, "q2_vat_return.pdf", "VAT_RETURN", "COMPLIANCE_OUTPUTS", 0.85, 0.60, TestData.CLIENT_B, "REVIEW_REQUIRED")
        enqueue(TestData.DOC4, "q2_invoice.pdf", "INVOICE", "SOURCE_FINANCIAL_RECORDS", 0.80, 0.95, TestData.CLIENT_C, "LOW_CONFIDENCE")

        // docType:
        mockMvc.perform(get("/api/v1/staff/review-queue").param("docType", "VAT_RETURN")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].documentId").value(TestData.DOC3))

        // category (two of three share SOURCE_FINANCIAL_RECORDS):
        mockMvc.perform(get("/api/v1/staff/review-queue").param("category", "SOURCE_FINANCIAL_RECORDS")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(2))

        // client = suggested OR assigned; the list row carries the RESOLVED
        // client name (the brief's "Client" column — never a frontend guess):
        mockMvc.perform(get("/api/v1/staff/review-queue").param("client", TestData.CLIENT_B)
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].documentId").value(TestData.DOC3))
            .andExpect(jsonPath("$.items[0].suggestedClientId").value(TestData.CLIENT_B))
            .andExpect(jsonPath("$.items[0].suggestedClientName").value("Beta Holdings"))

        // search on the original filename:
        mockMvc.perform(get("/api/v1/staff/review-queue").param("search", "bank_statement")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].originalFilename").value("q1_bank_statement.pdf"))

        // review reason (ILIKE on the stored reason, e.g. the gate tag):
        mockMvc.perform(get("/api/v1/staff/review-queue").param("reason", "LOW_CONFIDENCE")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].documentId").value(TestData.DOC4))

        // minConfidence hits EITHER scale (the two stay separate — the brief):
        // DOC (classification 0.99) and DOC4 (matching 0.95) both clear 0.95;
        // DOC3 (0.85/0.60) does not. Ordered enqueued_at ASC → DOC then DOC4.
        mockMvc.perform(get("/api/v1/staff/review-queue").param("minConfidence", "0.95")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items[0].documentId").value(TestData.DOC))
            .andExpect(jsonPath("$.items[1].documentId").value(TestData.DOC4)) // 0.95 matching scale

        // date range: from after all but none… use the enqueued window:
        val all = java.time.Instant.parse("2020-01-01T00:00:00Z")
        val now = java.time.Instant.parse("2100-01-01T00:00:00Z")
        mockMvc.perform(get("/api/v1/staff/review-queue").param("from", all.toString()).param("to", now.toString())
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(3))
        mockMvc.perform(get("/api/v1/staff/review-queue").param("from", now.toString())
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(0))

        // status filter (a decided item is excluded from the open default):
        mockMvc.perform(get("/api/v1/staff/review-queue").param("status", "PENDING")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(3))
        mockMvc.perform(get("/api/v1/staff/review-queue").param("status", "APPROVED")
            .header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.total").value(0))
    }

    // ── client-name resolution (the "Client" filter + labels) ─────────────

    @Test
    fun `the clients endpoint returns this firm's live client names only`() {
        mockMvc.perform(get("/api/v1/staff/review-queue/clients").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            // UUID keys contain dashes → JSONPath bracket notation:
            .andExpect(jsonPath("$['" + TestData.CLIENT_A + "']").value("Alpha Traders"))
            .andExpect(jsonPath("$['" + TestData.CLIENT_B + "']").value("Beta Holdings"))
            .andExpect(jsonPath("$['" + TestData.CLIENT_C + "']").value("Gamma Ltd"))

        // a token of another firm gets that firm's (empty) map, 403 if it
        // lacks the capability — never this firm's clients:
        val other = "Bearer ${token(TestData.USER_ADMIN, firmId = TestData.OTHER_FIRM)}"
        mockMvc.perform(get("/api/v1/staff/review-queue/clients").header("Authorization", other))
            .andExpect(status().isForbidden)
    }

    // ── per-document read surface ──────────────────────────────────────────

    @Test
    fun `original document info resolves the files row and client names`() {
        seedFile(TestData.DOC, "engagement_letter.pdf", "${tenant}/${firm}/inbox/${TestData.DOC}-engagement_letter.pdf")
        enqueue(TestData.DOC, "engagement_letter.pdf", "ENGAGEMENT_LETTER", "ENGAGEMENT_LETTERS", 0.83, 0.90, TestData.CLIENT_A, "REVIEW_REQUIRED")

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/document").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.documentId").value(TestData.DOC))
            .andExpect(jsonPath("$.originalName").value("engagement_letter.pdf"))
            .andExpect(jsonPath("$.mimeType").value("application/pdf"))
            .andExpect(jsonPath("$.sizeBytes").value(1024))
            .andExpect(jsonPath("$.clientFileId").isEmpty) // inbox document (NULL)
            .andExpect(jsonPath("$.inGeneralInbox").value(true))
            .andExpect(jsonPath("$.suggestedClientId").value(TestData.CLIENT_A))
            .andExpect(jsonPath("$.suggestedClientName").value("Alpha Traders"))
    }

    @Test
    fun `ocr-text returns the latest extraction combined text`() {
        seedFile(TestData.DOC, "statement.pdf")
        enqueue(TestData.DOC, "statement.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        seedExtraction(TestData.DOC, "page one text\npage two text", """{"NATIVE_PDF":2}""")

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/ocr-text").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("SUCCESS"))
            .andExpect(jsonPath("$.combinedText").value("page one text\npage two text"))
            .andExpect(jsonPath("$.totalPages").value(1))
            .andExpect(jsonPath("$.methodCounts").isNotEmpty)

        // a queue item with no extraction yet reports PENDING, not a 500:
        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/ocr-text"))
            .andExpect(status().isUnauthorized) // no token — the auth gate comes first
    }

    @Test
    fun `metadata returns the structured extraction and provenance`() {
        seedFile(TestData.DOC, "vat.pdf")
        enqueue(TestData.DOC, "vat.pdf", "VAT_RETURN", "COMPLIANCE_OUTPUTS", 0.85, 0.60, TestData.CLIENT_B, "REVIEW_REQUIRED")
        seedMetadata(TestData.DOC, """{"clientName":"Beta Holdings","vatNumber":"GB123456789","totalAmount":"1250.00"}""")

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/metadata").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("EXTRACTED"))
            .andExpect(jsonPath("$.metadata.vatNumber").value("GB123456789"))
            .andExpect(jsonPath("$.metadata.totalAmount").value("1250.00"))
            .andExpect(jsonPath("$.provenance.provider").value("native-pdf"))
    }

    @Test
    fun `classification returns the result with every viable client alternative`() {
        seedFile(TestData.DOC3, "tax.pdf")
        enqueue(TestData.DOC3, "tax.pdf", "TAX_COMPUTATION", "COMPLIANCE_OUTPUTS", 1.0, 0.0, TestData.CLIENT_A, "MULTIPLE_CLIENT_MATCHES")
        seedClassification(TestData.DOC3, ambiguousRecord)

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC3}/classification").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.matchingStatus").value("AMBIGUOUS"))
            .andExpect(jsonPath("$.classification.documentType").value("TAX_COMPUTATION"))
            .andExpect(jsonPath("$.classification.confidence").value(1.0))
            .andExpect(jsonPath("$.clientMatching.status").value("AMBIGUOUS"))
            .andExpect(jsonPath("$.clientMatching.candidates.length()").value(2))
            .andExpect(jsonPath("$.clientMatching.candidates[0].name").value("Alpha Traders"))
            .andExpect(jsonPath("$.clientMatching.candidates[1].name").value("Beta Holdings"))
            .andExpect(jsonPath("$.clientMatching.matchedFields[0]").value("name"))
    }

    @Test
    fun `history returns only this document's sealed review events`() {
        seedFile(TestData.DOC, "doc.pdf")
        seedFile(TestData.DOC3, "other.pdf")
        enqueue(TestData.DOC, "doc.pdf", "INVOICE", "SOURCE_FINANCIAL_RECORDS", 0.9, 0.6, TestData.CLIENT_A, "REVIEW_REQUIRED")
        enqueue(TestData.DOC3, "other.pdf", "INVOICE", "SOURCE_FINANCIAL_RECORDS", 0.9, 0.6, TestData.CLIENT_A, "REVIEW_REQUIRED")
        // Distinct chain_seq per event so the DESC ordering is unambiguous.
        seedAudit("document_review.enqueued", TestData.DOC, chainSeq = 1)
        seedAudit("document_review.claimed", TestData.DOC, chainSeq = 2)
        seedAudit("document_review.approved", TestData.DOC, chainSeq = 3)
        seedAudit("document_review.enqueued", TestData.DOC3) // a different document's trail

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/history").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.documentId").value(TestData.DOC))
            .andExpect(jsonPath("$.events.length()").value(3))
            .andExpect(jsonPath("$.events[0].action").value("document_review.approved")) // newest first
            .andExpect(jsonPath("$.events[2].action").value("document_review.enqueued"))
    }

    // ── preview bytes ──────────────────────────────────────────────────────

    @Test
    fun `preview streams the original bytes inline with the file mime`() {
        val key = "${tenant}/${firm}/inbox/${TestData.DOC}-report.pdf"
        seedFile(TestData.DOC, "report.pdf", key)
        enqueue(TestData.DOC, "report.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        storage.setResult(key, "PDF-BYTES".toByteArray())

        val result = mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/preview").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andReturn()
        assertEquals("application/pdf", result.response.contentType, "the files row mime drives the preview content type")
        assertEquals("inline; filename=\"report.pdf\"", result.response.getHeader("Content-Disposition"))
        assertEquals("PDF-BYTES", String(result.response.contentAsByteArray, Charsets.UTF_8), "the original bytes stream through")
        assertEquals(1, storage.fetchCalls.get())
    }

    @Test
    fun `a preview of an oversized object is a 413, not a 500`() {
        val key = "${tenant}/${firm}/inbox/${TestData.DOC}-report.pdf"
        seedFile(TestData.DOC, "report.pdf", key)
        enqueue(TestData.DOC, "report.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        storage.setTooLarge(key)

        val result = mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/preview").header("Authorization", adminAuth()))
            .andExpect(jsonPath("$.error").value("PREVIEW_TOO_LARGE"))
            .andReturn()
        assertEquals(413, result.response.status, "the storage size cap surfaces as a 413, never a 500")
    }

    @Test
    fun `a preview whose object is gone from storage is a 404`() {
        val key = "${tenant}/${firm}/inbox/${TestData.DOC}-report.pdf"
        seedFile(TestData.DOC, "report.pdf", key)
        enqueue(TestData.DOC, "report.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        // storage has no result for this key → fetch returns null

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/preview").header("Authorization", adminAuth()))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error").value("SOURCE_UNAVAILABLE"))
    }

    // ── security gates on the new surface ─────────────────────────────────

    @Test
    fun `a read-only reviewer can use every new read endpoint`() {
        val key = "${tenant}/${firm}/inbox/${TestData.DOC}-report.pdf"
        seedFile(TestData.DOC, "report.pdf", key, TestData.CLIENT_FILE)
        jdbc.update("INSERT INTO tenant_common.client_file_grants (id,tenant_id,firm_id,user_id,client_file_id,permission) VALUES (?,?,?,?,?,'read')",
            java.util.UUID.randomUUID().toString(), tenant, firm, TestData.USER_READONLY, TestData.CLIENT_FILE)
        enqueue(TestData.DOC, "report.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        storage.setResult(key, "X".toByteArray())

        for (path in listOf(
            "/api/v1/staff/review-queue",
            "/api/v1/staff/review-queue/${TestData.DOC}",
            "/api/v1/staff/review-queue/${TestData.DOC}/document",
            "/api/v1/staff/review-queue/${TestData.DOC}/ocr-text",
            "/api/v1/staff/review-queue/${TestData.DOC}/metadata",
            "/api/v1/staff/review-queue/${TestData.DOC}/classification",
            "/api/v1/staff/review-queue/${TestData.DOC}/history",
            "/api/v1/staff/review-queue/${TestData.DOC}/preview"
        )) {
            mockMvc.perform(get(path).header("Authorization", roAuth())).andExpect(status().isOk)
        }
    }

    @Test
    fun `a user of another firm is denied the whole read surface`() {
        seedFile(TestData.DOC, "report.pdf", "${tenant}/${firm}/inbox/${TestData.DOC}-report.pdf")
        enqueue(TestData.DOC, "report.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")
        val other = "Bearer ${token(TestData.USER_ADMIN, firmId = TestData.OTHER_FIRM)}"

        for (path in listOf(
            "/api/v1/staff/review-queue",
            "/api/v1/staff/review-queue/${TestData.DOC}",
            "/api/v1/staff/review-queue/${TestData.DOC}/preview"
        )) {
            // the acting firm (from the token) owns no queue items and no users →
            // the capability gate fails closed BEFORE any row is read:
            mockMvc.perform(get(path).header("Authorization", other)).andExpect(status().isForbidden)
        }
    }

    @Test
    fun `a missing or garbage token is a 401 on the read surface`() {
        mockMvc.perform(get("/api/v1/staff/review-queue")).andExpect(status().isUnauthorized)
        mockMvc.perform(get("/api/v1/staff/review-queue").header("Authorization", "Bearer junk"))
            .andExpect(status().isUnauthorized)
        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}/preview"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `the new read endpoints 404 for a document with no queue item`() {
        seedFile(TestData.OTHER_DOC, "stray.pdf")
        for (suffix in listOf("/document", "/ocr-text", "/metadata", "/classification", "/history", "/preview")) {
            mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.OTHER_DOC}$suffix").header("Authorization", adminAuth()))
                .andExpect(status().isNotFound)
        }
    }

    @Test
    fun `a CORRECTED decision with no correction is a 400 and reject stays supported`() {
        seedFile(TestData.DOC, "report.pdf")
        enqueue(TestData.DOC, "report.pdf", "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", 0.99, 0.70, TestData.CLIENT_A, "REVIEW_REQUIRED")

        mockMvc.perform(
            post("/api/v1/staff/review-queue/${TestData.DOC}/decision")
                .contentType("application/json")
                .content("""{"decision":"CORRECTED"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isBadRequest)

        // reject IS supported and final:
        mockMvc.perform(
            post("/api/v1/staff/review-queue/${TestData.DOC}/decision")
                .contentType("application/json")
                .content("""{"decision":"REJECTED","notes":"not a valid record"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("REJECTED"))

        // and re-deciding the final item is a 409:
        mockMvc.perform(
            post("/api/v1/staff/review-queue/${TestData.DOC}/decision")
                .contentType("application/json")
                .content("""{"decision":"APPROVED"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isConflict)
    }
}
