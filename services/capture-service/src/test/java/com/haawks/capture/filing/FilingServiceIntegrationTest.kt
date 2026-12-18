package com.haawks.capture.filing

import com.haawks.capture.correction.CorrectionService
import com.haawks.capture.review.ReviewStatus
import com.haawks.capture.store.DocumentClassificationStore
import com.haawks.capture.support.TestData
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

/**
 * Automatic / staff-assisted Filing (§12–§14) against a real (H2) DB,
 * driving [FilingService] end-to-end over the shared `tenant_common`
 * tables: `files`, `client_files`, `folders`, `client_file_grants`,
 * `work_group_members` + the V6 `document_filing` record.
 *
 * §13 "full chain" and §14 "strict boundaries" are exercised here against
 * the ACTUAL DB (not mocked stores): an APPROVED document is placed into
 * its Client File → financial-year folder → category subfolder, the
 * original storage object is untouched, the placement record is idempotent
 * (one row, no re-move on retry), and every undeterminable / unauthorized
 * destination fails closed and is recorded — never guessed.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class FilingServiceIntegrationTest {

    @Autowired private lateinit var filing: FilingService
    @Autowired private lateinit var filingStore: FilingStore
    @Autowired private lateinit var correction: CorrectionService
    @Autowired private lateinit var classification: DocumentClassificationStore
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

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
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    // ── seeding ───────────────────────────────────────────────────────────

    private fun seedDocument(documentId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, storage_key, original_name, deleted_at) " +
                "VALUES (?, ?, ?, ?, ?, NULL)",
            documentId, tenant, firm, "${tenant}/${firm}/$documentId-report.pdf", "report.pdf"
        )
    }

    private fun seedClient(clientId: String, name: String) {
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            clientId, tenant, firm, name, "{'a@b.co'}", "W1A 1AA", "{}"
        )
    }

    private fun seedDedicatedFile(clientId: String, fileId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.client_files " +
                "(id, tenant_id, firm_id, client_id, matter_ref, name, status) " +
                "VALUES (?, ?, ?, ?, 'DEFAULT', ?, 'ACTIVE')",
            fileId, tenant, firm, clientId, "Default File"
        )
    }

    private fun seedQueueApproved(
        documentId: String, suggestedClientId: String?, metadataJson: String,
        documentType: String? = "BANK_STATEMENT", category: String? = "SOURCE_FINANCIAL_RECORDS"
    ) {
        jdbc.update(
            "INSERT INTO tenant_common.document_review_queue " +
                "(id, tenant_id, firm_id, document_id, original_filename, document_type, category, " +
                " metadata, suggested_client_id, status, reviewer_user_id, enqueued_at, updated_at) " +
                "VALUES (?, ?, ?, ?, 'report.pdf', ?, ?, ?, ?, 'APPROVED', ?, NOW(), NOW())",
            java.util.UUID.randomUUID().toString(), tenant, firm, documentId,
            documentType, category, metadataJson, suggestedClientId, TestData.USER_ADMIN
        )
    }

    private fun seedClassification(documentId: String, category: String?) {
        TenantContext.set(tenant, firm)
        try {
            classification.upsert(
                documentId = documentId, tenantId = tenant, firmId = firm,
                ocrEventId = "evt-$documentId", documentType = "BANK_STATEMENT",
                category = category, classificationStatus = "CLASSIFIED",
                classificationConfidence = 0.98, matchingStatus = "MATCHED",
                matchedClientId = TestData.CLIENT_A, matchingConfidence = 0.99,
                resultJson = "{}", documentExcerpt = null, errors = null
            )
        } finally {
            TenantContext.clear()
        }
    }

    private fun seedUserRole(userId: String, roleId: String, perms: String, status: String = "ACTIVE") {
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?, ?, 'R', ?, TRUE)",
            roleId, firm, perms
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?, ?, ?, ?, ?)",
            userId, tenant, firm, "u-$userId@t.test", status
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId
        )
    }

    private fun seedWriteGrant(userId: String, fileId: String, permission: String = "write") {
        jdbc.update(
            "INSERT INTO tenant_common.client_file_grants " +
                "(id, tenant_id, firm_id, user_id, client_file_id, permission, revoked_at, expires_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, NULL, NULL)",
            java.util.UUID.randomUUID().toString(), tenant, firm, userId, fileId, permission
        )
    }

    private fun seedWorkGroup(userId: String, fileId: String, permission: String = "write") {
        jdbc.update(
            "INSERT INTO tenant_common.work_group_members " +
                "(id, tenant_id, firm_id, work_group_id, user_id, client_file_id, permission) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            java.util.UUID.randomUUID().toString(), tenant, firm, "wg-1", userId, fileId, permission
        )
    }

    private fun folderCountForFile(fileId: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.folders WHERE client_file_id = ?", fileId)["n"] as Number).toInt()

    private fun auditCount(action: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action)["n"] as Number).toInt()

    // ── 1. happy path: an APPROVED document is placed, provenance intact ─

    @Test
    fun `an approved document is placed into its client file year and category folders`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, actorUserId = null)

        assertEquals(FilingStatus.FILIED, outcome.status)
        assertNotNull(outcome.finalFolderId)
        assertEquals("FY 2024/25/Source Financial Records/Bank Statements", outcome.finalFolderPath)

        // The document row now points at the destination folder (a MOVE, not a copy):
        val folderId = jdbc.queryForObject(
            "SELECT folder_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )
        assertEquals(outcome.finalFolderId, folderId)

        // The original storage object is UNTOUCHED (§6 "don't move/delete the original"):
        val storageKey = jdbc.queryForObject(
            "SELECT storage_key FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )
        assertEquals("${tenant}/${firm}/${TestData.DOC}-report.pdf", storageKey)

        // The placement record carries full provenance:
        val row = filing.location(tenant, firm, TestData.DOC)!!
        assertEquals(TestData.CLIENT_A, row.clientId)
        assertEquals(TestData.CLIENT_FILE, row.clientFileId)
        assertEquals("SOURCE_FINANCIAL_RECORDS", row.category)
        assertEquals("2024/25", row.financialYear)
        assertEquals(FilingMethod.AUTO, row.method)
        assertEquals(TestData.USER_ADMIN, row.approvedBy)
        assertEquals("report.pdf", row.originalFilename)
        assertNotNull(row.filedAt)
        assertEquals(1, auditCount("document_filing.completed"))
    }

    // ── 2. re-file idempotency: one record, no re-move ────────────────────

    @Test
    fun `re-triggering a FILIED document is a no-op with a single record and no re-move`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        val first = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        val folderAfterFirst = jdbc.queryForObject(
            "SELECT folder_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )

        val second = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        assertEquals("already filed (no-op)", second.reason)
        assertEquals(first.finalFolderId, second.finalFolderId)

        val folderAfterSecond = jdbc.queryForObject(
            "SELECT folder_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )
        assertEquals(folderAfterFirst, folderAfterSecond, "the document is not re-moved")

        assertEquals(1, filingLocationCount(TestData.DOC), "exactly one filing record per document")
        // Only the first attempt lands a "completed" event:
        assertEquals(1, auditCount("document_filing.completed"))
    }

    private fun filingLocationCount(documentId: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.document_filing WHERE document_id = ?", documentId)["n"] as Number).toInt()

    // ── 3. no filing before approval / for a rejected document ───────────

    @Test
    fun `a rejected document never enters filing`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        // Seed the queue row straight to REJECTED:
        jdbc.update(
            "INSERT INTO tenant_common.document_review_queue " +
                "(id, tenant_id, firm_id, document_id, document_type, category, metadata, status, enqueued_at, updated_at) " +
                "VALUES (?, ?, ?, ?, 'BANK_STATEMENT', 'SOURCE_FINANCIAL_RECORDS', '{}', 'REJECTED', NOW(), NOW())",
            java.util.UUID.randomUUID().toString(), tenant, firm, TestData.DOC
        )

        val ex = org.junit.jupiter.api.Assertions.assertThrows(FilingSourceException::class.java) {
            filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        }
        assertTrue(ex.message!!.contains("not APPROVED/CORRECTED"))
        assertNull(filing.location(tenant, firm, TestData.DOC), "no filing record is created for a rejected document")
    }

    @Test
    fun `an item with no queue row cannot file`() {
        seedDocument(TestData.OTHER_DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        val ex = org.junit.jupiter.api.Assertions.assertThrows(FilingSourceException::class.java) {
            filing.file(tenant, firm, TestData.OTHER_DOC, FilingMethod.AUTO, null)
        }
        assertTrue(ex.message!!.contains("no review-queue item"))
    }

    // ── 4. no filing with an unresolved client (§3) ───────────────────────

    @Test
    fun `an approved document with no resolved client fails filing`() {
        seedDocument(TestData.DOC)
        seedQueueApproved(TestData.DOC, suggestedClientId = null, metadataJson = """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        assertEquals(FilingStatus.FAILED, outcome.status)
        assertTrue(outcome.reason!!.contains("no resolved client"))
        val row = filing.location(tenant, firm, TestData.DOC)!!
        assertEquals(FilingStatus.FAILED, row.status)
        assertEquals(1, auditCount("document_filing.failed"))
    }

    // ── 5. undeterminable destination → exception, never guess (§12) ────

    @Test
    fun `a document with no financial year uses category and type folders and stays retryable`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"companyName":"ABC Limited"}""") // no financialYear
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        assertEquals(FilingStatus.EXCEPTION, outcome.status)
        assertTrue(outcome.reason!!.contains("financial year is unavailable"))
        assertEquals("Source Financial Records/Bank Statements", outcome.finalFolderPath)
        assertEquals(2, folderCountForFile(TestData.CLIENT_FILE), "category and type are still safely organized")
        assertEquals(1, auditCount("document_filing.exception"))
    }

    @Test
    fun `supplying the missing financial year via a correction lets the retry succeed`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"companyName":"ABC Limited"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        val first = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        assertEquals(FilingStatus.EXCEPTION, first.status)

        // A staff correction supplies the missing financial year (the D-010
        // gate requires the acting user to carry a write capability):
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")
        correction.correctMetadata(tenant, firm, TestData.DOC,
            "financialYear", "2023/24", "staff confirmed the year", TestData.USER_STAFF)

        val retry = filing.file(tenant, firm, TestData.DOC, FilingMethod.MANUAL_RETRY, null)
        assertEquals(FilingStatus.FILIED, retry.status)
        assertEquals("FY 2023/24/Source Financial Records/Bank Statements", retry.finalFolderPath)
        assertEquals(1, filingLocationCount(TestData.DOC), "still one record after the retry")
        assertEquals(1, auditCount("document_filing.retried"))
    }

    @Test
    fun `a document with no determinable category returns to exception`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        // No category on the queue snapshot AND no classification row category:
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""",
            documentType = null, category = null)
        seedClassification(TestData.DOC, category = null) // no category anywhere

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        assertEquals(FilingStatus.EXCEPTION, outcome.status)
        assertTrue(outcome.reason!!.contains("no category / type"))
    }

    @Test
    fun `an unknown suggested client (no dedicated file) is undeterminable → exception`() {
        seedDocument(TestData.DOC)
        // No client_files / clients row for this client id:
        seedQueueApproved(TestData.DOC, "00000000-0000-0000-0000-00000000dead", """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        assertEquals(FilingStatus.EXCEPTION, outcome.status)
        assertTrue(outcome.reason!!.contains("no dedicated client file"))
    }

    // ── 6. folder reuse: a second document reuses, never duplicates ──────

    @Test
    fun `a second document in the same destination reuses the existing folders`() {
        seedDocument(TestData.DOC)
        seedDocument(TestData.OTHER_DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedQueueApproved(TestData.OTHER_DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")
        seedClassification(TestData.OTHER_DOC, "SOURCE_FINANCIAL_RECORDS")

        val a = filing.file(tenant, firm, TestData.DOC, FilingMethod.AUTO, null)
        val b = filing.file(tenant, firm, TestData.OTHER_DOC, FilingMethod.AUTO, null)

        assertEquals(FilingStatus.FILIED, a.status)
        assertEquals(FilingStatus.FILIED, b.status)
        assertEquals(a.finalFolderId, b.finalFolderId, "both land in the SAME folder (reused, not duplicated)")
        // FY + category + supported document type:
        assertEquals(3, folderCountForFile(TestData.CLIENT_FILE))
    }

    // ── 7. the grant gate (object-level, §9) ─────────────────────────────

    @Test
    fun `a staff-assisted filing without a write grant fails, with a grant succeeds`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")

        // No grant on the dedicated file → FAILED:
        val denied = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, TestData.USER_STAFF)
        assertEquals(FilingStatus.FAILED, denied.status)
        assertTrue(denied.reason!!.contains("no write grant"))

        // Grant the file → the same trigger now succeeds:
        seedWriteGrant(TestData.USER_STAFF, TestData.CLIENT_FILE, "write")
        val allowed = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, TestData.USER_STAFF)
        assertEquals(FilingStatus.FILIED, allowed.status)
        assertEquals(1, filingLocationCount(TestData.DOC))
    }

    @Test
    fun `a role with the wildcard bypasses the object grant check`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")
        seedUserRole(TestData.USER_ADMIN, TestData.ROLE_ADMIN, """["*"]""") // no object grant seeded

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, TestData.USER_ADMIN)
        assertEquals(FilingStatus.FILIED, outcome.status, "a `*` role bypasses the per-file grant tier")
    }

    @Test
    fun `an inactive user holds no role and is denied the object tier`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")
        seedUserRole(TestData.USER_INACTIVE, TestData.ROLE_STAFF, """["client_file:write"]""", status = "INACTIVE")

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, TestData.USER_INACTIVE)
        assertEquals(FilingStatus.FAILED, outcome.status, "an INACTIVE user has no capabilities → no bypass, no grant")
    }

    @Test
    fun `a read-only grant does not satisfy a write filing`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")
        seedUserRole(TestData.USER_READONLY, TestData.ROLE_READONLY, """["client_file:read"]""")
        seedWriteGrant(TestData.USER_READONLY, TestData.CLIENT_FILE, "read") // a READ grant only

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, TestData.USER_READONLY)
        assertEquals(FilingStatus.FAILED, outcome.status, "a 'read' grant is not sufficient for a write filing")
    }

    @Test
    fun `a work-group write membership satisfies the object grant`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:read"]""")
        seedWorkGroup(TestData.USER_STAFF, TestData.CLIENT_FILE, "write")

        val outcome = filing.file(tenant, firm, TestData.DOC, FilingMethod.STAFF_ASSISTED, TestData.USER_STAFF)
        assertEquals(FilingStatus.FILIED, outcome.status, "a work-group write membership grants the object tier")
    }

    // ── 8. cross-firm / cross-tenant isolation (fail-closed, §9) ─────────

    @Test
    fun `a cross-firm trigger cannot read the document's queue decision`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedQueueApproved(TestData.DOC, TestData.CLIENT_A, """{"financialYear":"2024/25"}""")
        seedClassification(TestData.DOC, "SOURCE_FINANCIAL_RECORDS")

        // Filing under OTHER_FIRM: the queue decision is firm-scoped, so the
        // document's APPROVED item is INVISIBLE there → fail-closed (the
        // document does not enter another firm's filing, no destination is
        // guessed, no record is written there either, §9 "no cross-firm"):
        val ex = org.junit.jupiter.api.Assertions.assertThrows(FilingSourceException::class.java) {
            filing.file(tenant, TestData.OTHER_FIRM, TestData.DOC, FilingMethod.STAFF_ASSISTED, null)
        }
        assertTrue(ex.message!!.contains("no review-queue item"))
        TenantContext.set(tenant, TestData.OTHER_FIRM)
        try {
            assertNull(filingStore.byDocument(TestData.DOC, tenant, TestData.OTHER_FIRM),
                "no filing record exists in the other firm")
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `a cross-tenant store read is refused at the boundary`() {
        TenantContext.set(tenant, firm)
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            filingStore.byDocument(TestData.DOC, TestData.OTHER_TENANT, firm)
        }
        assertTrue(ex.message!!.contains("TenantContext mismatch"))
        TenantContext.clear()
    }
}
