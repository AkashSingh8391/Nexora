package com.nexora.capture.filing

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.matching.ClientRecordRepository
import com.nexora.capture.review.ReviewAuditRecorder
import com.nexora.capture.review.ReviewAuthorization
import com.nexora.capture.review.ReviewQueueService
import com.nexora.capture.review.ReviewStatus
import com.nexora.capture.store.DocumentConfidenceStore
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.capture.support.TestData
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

/**
 * The approval → filing hand-off (§11 / §13) against a real (H2) DB,
 * driving the ACTUAL [ReviewQueueService] (the wired one, auto-file OFF —
 * the default) plus a re-wired instance with auto-file ON, over the shared
 * `tenant_common` tables.
 *
 * §13 "full chain": APPROVED → (auto-file ON) filed in the same call;
 * (auto-file OFF) PENDING intent recorded, placement on an explicit
 * trigger. Idempotent approvals (§3): a second approve seals no second
 * audit event and creates no duplicate filing record. A REJECTED document
 * NEVER files (§3). A filing failure never fails the decision (§8).
 */
@SpringBootTest(properties = [
    "spring.profiles.active=test",
    // This suite explicitly exercises the disabled hand-off and a separately
    // wired enabled hand-off; production's default is verified elsewhere.
    "nexora.capture.filing.auto-file-enabled=false"
])
class ReviewQueueFilingIntegrationTest {

    @Autowired private lateinit var service: ReviewQueueService
    @Autowired private lateinit var queue: DocumentReviewQueueStore
    @Autowired private lateinit var confidence: DocumentConfidenceStore
    @Autowired private lateinit var clients: ClientRecordRepository
    @Autowired private lateinit var auth: ReviewAuthorization
    @Autowired private lateinit var audit: ReviewAuditRecorder
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var filing: FilingService
    @Autowired private lateinit var filingStore: FilingStore
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    /** The same wiring as the context, but with auto-file ON (§"high-confidence
     *  documents may be processed automatically ONLY where the approved
     *  workflow allows it" — the switch, not a bypass of review). */
    private val autoFileService: ReviewQueueService by lazy {
        ReviewQueueService(queue, confidence, clients, auth, audit, objectMapper,
            filing, FilingProperties(autoFileEnabled = true))
    }

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_file_grants")
        jdbc.update("DELETE FROM tenant_common.work_group_members")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")
        seedTeam()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    // ── seeding ───────────────────────────────────────────────────────────

    private fun seedTeam() {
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

    private fun seedDocument(documentId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, storage_key, original_name, deleted_at) " +
                "VALUES (?, ?, ?, ?, ?, NULL)",
            documentId, tenant, firm, "${tenant}/${firm}/$documentId-report.pdf", "report.pdf"
        )
    }

    private fun seedClient(clientId: String, name: String, fileId: String? = null) {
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

    private fun enqueue(documentId: String, suggestedClientId: String?, metadataJson: String) {
        TenantContext.set(tenant, firm)
        try {
            queue.upsertIfOpen(
                documentId = documentId, tenantId = tenant, firmId = firm,
                originalFilename = "report.pdf",
                documentType = "BANK_STATEMENT", category = "SOURCE_FINANCIAL_RECORDS",
                metadataJson = metadataJson,
                classificationConfidence = 0.98, clientMatchingConfidence = 0.70,
                suggestedClientId = suggestedClientId,
                reviewReason = "REVIEW_REQUIRED: LOW_MATCHING_CONFIDENCE"
            )
        } finally {
            TenantContext.clear()
        }
    }

    private fun auditCount(action: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action)["n"] as Number).toInt()

    private fun filingCount(documentId: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.document_filing WHERE document_id = ?", documentId)["n"] as Number).toInt()

    private fun filingStatus(documentId: String): String? =
        jdbc.queryForList(
            "SELECT status FROM tenant_common.document_filing WHERE document_id = ? AND tenant_id = ? AND firm_id = ?",
            arrayOf(documentId, tenant, firm), String::class.java
        ).singleOrNull()

    private fun fileFolderId(documentId: String): String? =
        jdbc.queryForList(
            "SELECT folder_id FROM tenant_common.files WHERE id = ?",
            arrayOf(documentId), String::class.java
        ).singleOrNull()

    // ── 1. auto-file ON: approve files in the same call (full chain, §13) ─

    @Test
    fun `with auto-file enabled an approval files the document in the same call`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        enqueue(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")

        val row = autoFileService.approve(tenant, firm, TestData.DOC, TestData.USER_ADMIN)
        assertEquals(ReviewStatus.APPROVED, row.status)

        assertEquals(FilingStatus.FILIED.name, filingStatus(TestData.DOC), "the document is placed")
        val folderId = fileFolderId(TestData.DOC)!!
        val folderPath = jdbc.queryForList(
            "SELECT path FROM tenant_common.folders WHERE id = ?",
            arrayOf(folderId), String::class.java
        ).single()
        assertEquals("FY 2024/25/Source Financial Records/Bank Statements", folderPath)
        // The filing record carries the provenance:
        val rec = filingStore.byDocumentScoped(TestData.DOC)!!
        assertEquals(TestData.USER_ADMIN, rec.approvedBy)
        assertEquals(FilingMethod.AUTO, rec.method)
        assertNotNull(rec.filedAt)
        assertEquals(1, auditCount("document_filing.completed"))
        // And the original object ref is preserved on the record:
        assertEquals("${tenant}/${firm}/${TestData.DOC}-report.pdf", rec.originalStorageKey)
    }

    // ── 2. auto-file OFF (default): PENDING intent, then an explicit trigger ─

    @Test
    fun `with auto-file disabled an approval records a PENDING intent and placement waits`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        enqueue(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")

        service.approve(tenant, firm, TestData.DOC, TestData.USER_ADMIN)

        assertEquals(FilingStatus.PENDING.name, filingStatus(TestData.DOC), "the intent is recorded")
        assertNull(fileFolderId(TestData.DOC), "no placement yet")
        assertEquals(0, auditCount("document_filing.completed"))

        // The explicit trigger performs the placement (the §13 retry path):
        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, actorUserId = null)
        assertEquals(FilingStatus.FILIED, outcome.status)
        assertEquals(1, filingCount(TestData.DOC), "still one record")
        assertNotNull(fileFolderId(TestData.DOC))
    }

    // ── 3. idempotent approval (§3) ───────────────────────────────────────

    @Test
    fun `a repeated approval seals no second event and creates no duplicate record`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        enqueue(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")

        autoFileService.approve(tenant, firm, TestData.DOC, TestData.USER_ADMIN)
        autoFileService.approve(tenant, firm, TestData.DOC, TestData.USER_ADMIN) // replay

        assertEquals(1, auditCount("document_review.approved"), "exactly one decision event")
        assertEquals(1, filingCount(TestData.DOC), "exactly one filing record")
        assertEquals(1, auditCount("document_filing.completed"), "exactly one filing event")
        assertEquals(FilingStatus.FILIED.name, filingStatus(TestData.DOC))
    }

    // ── 4. a rejected document never files (§3) ──────────────────────────

    @Test
    fun `a rejected document never enters filing`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        enqueue(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")

        val row = service.decide(
            tenant, firm, TestData.DOC, ReviewStatus.REJECTED, TestData.USER_ADMIN,
            notes = "not a valid record"
        )
        assertEquals(ReviewStatus.REJECTED, row.status)

        assertEquals(0, filingCount(TestData.DOC), "no filing record exists for a rejected document")
        assertNull(fileFolderId(TestData.DOC))
        assertEquals(0, auditCount("document_filing.completed"))
    }

    // ── 5. a CORRECTED decision files under the corrected destination ─────

    @Test
    fun `a corrected-then-approved document files under the corrected client and category`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co", fileId = "bb11bb11-1111-1111-1111-111111111111")
        enqueue(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")

        autoFileService.decide(
            tenant, firm, TestData.DOC, ReviewStatus.CORRECTED, TestData.USER_ADMIN,
            assignedClientId = TestData.CLIENT_B, assignedCategory = "COMPLIANCE_OUTPUTS",
            notes = "actually Other Co's VAT output"
        )

        val rec = filingStore.byDocumentScoped(TestData.DOC)!!
        assertEquals(FilingStatus.FILIED, rec.status)
        assertEquals(TestData.CLIENT_B, rec.clientId, "the corrected client wins")
        assertEquals("COMPLIANCE_OUTPUTS", rec.category, "the corrected category wins")
        assertEquals("FY 2024/25/Compliance Outputs/Bank Statements", rec.finalFolderPath)
        // The reassignment is a first-class audit event (§11 "client reassignment"):
        assertEquals(1, auditCount("document_review.client_reassigned"))
    }

    // ── 6. a filing failure never fails the decision (§8) ────────────────

    @Test
    fun `approving through the decision endpoint also files the suggested client`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        enqueue(TestData.DOC, TestData.CLIENT_A, "{}")
        autoFileService.decide(tenant, firm, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_ADMIN)
        assertEquals(TestData.CLIENT_FILE, jdbc.queryForObject(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ?", String::class.java, TestData.DOC
        ))
    }

    @Test
    fun `approval without a year places the document under category and type and remains an exception`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        // No financial year anywhere → safe category/type fallback, no guessed year:
        enqueue(TestData.DOC, TestData.CLIENT_A, """{"companyName":"ABC Limited"}""")

        val row = autoFileService.approve(tenant, firm, TestData.DOC, TestData.USER_ADMIN)
        assertEquals(ReviewStatus.APPROVED, row.status, "the decision is recorded despite the filing failure")

        assertEquals(FilingStatus.EXCEPTION.name, filingStatus(TestData.DOC))
        val rec = filingStore.byDocumentScoped(TestData.DOC)!!
        assertEquals(TestData.CLIENT_FILE, jdbc.queryForObject(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ? AND folder_id IS NOT NULL",
            String::class.java, TestData.DOC
        ))
        assertEquals("Source Financial Records/Bank Statements", rec.finalFolderPath)
        assertTrue(rec.lastError!!.contains("financial year is unavailable"))
        assertEquals(0, auditCount("document_filing.completed"), "no false success is sealed")
        assertEquals(1, auditCount("document_filing.exception"))
    }

    // ── 7. unresolved client → the filing records FAILED, no placement (§3) ─

    @Test
    fun `an approval with no resolved client records the filing as FAILED, not a guess`() {
        seedDocument(TestData.DOC)
        enqueue(TestData.DOC, suggestedClientId = null, metadataJson = """{"financialYear":"2024/25"}""")

        // Auto-file OFF: the approval records the PENDING intent (placement
        // is deferred), the explicit trigger is where the unresolved client
        // is caught:
        service.approve(tenant, firm, TestData.DOC, TestData.USER_ADMIN)
        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, actorUserId = null)

        assertEquals(FilingStatus.FAILED, outcome.status)
        assertEquals(FilingStatus.FAILED.name, filingStatus(TestData.DOC))
        assertNull(fileFolderId(TestData.DOC), "no placement when the client is unresolved (§3)")
        val rec = filingStore.byDocumentScoped(TestData.DOC)!!
        assertTrue(rec.lastError!!.contains("no resolved client"))
        assertEquals(0, auditCount("document_filing.completed"), "no false success is sealed")
        assertEquals(1, auditCount("document_filing.failed"))
    }

    // ── tiny helpers ────────────────────────────────────────────────────────

    private fun FilingStore.byDocumentScoped(documentId: String): FilingStore.FilingRow? {
        TenantContext.set(tenant, firm)
        return try { byDocument(documentId, tenant, firm) } finally { TenantContext.clear() }
    }
}
