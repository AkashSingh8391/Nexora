package com.haawks.capture.review

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.matching.ClientRecordRepository
import com.haawks.capture.support.TestData
import com.haawks.capture.store.DocumentConfidenceStore
import com.haawks.capture.store.DocumentReviewQueueStore
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate

/**
 * H4 — bulk assignment against a real (H2) DB, driving the ACTUAL
 * [ReviewQueueService.bulkAssign]:
 *
 *  - a valid bulk CORRECTED assignment persists per document (client +
 *    category), each item is audited (decision + bulk events), the original
 *    queue snapshot is preserved (the corrected values are ADDITIONS, not
 *    overwrites — §5 "preserve original + correction history"),
 *  - a partially-failed batch (one item's client is not a live client of
 *    this firm, one item is already decided) reports per-document outcomes
 *    and the VALID items in the same call are still applied (safe partial
 *    failure — no all-or-nothing rollback),
 *  - a reviewer without decide rights gets a fail-closed rejection before
 *    any item is touched,
 *  - rejected / already-decided items are refused, never re-opened.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class BulkAssignmentIntegrationTest {

    @Autowired private lateinit var queue: DocumentReviewQueueStore
    @Autowired private lateinit var confidence: DocumentConfidenceStore
    @Autowired private lateinit var clients: ClientRecordRepository
    @Autowired private lateinit var auth: ReviewAuthorization
    @Autowired private lateinit var audit: ReviewAuditRecorder
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    /** The default (auto-file OFF) service — bulk assignment is decided
     *  CORRECTED; with the gate off the filing hand-off records a PENDING
     *  intent, never a physical placement. */
    private val service: ReviewQueueService by lazy {
        ReviewQueueService(queue, confidence, clients, auth, audit, objectMapper)
    }

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")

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
        // A read-only user: no write capability → bulk-assign must refuse.
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            "94222222-2222-2222-2222-222222222222", firm, "VIEWER", """["client_file:read"]""", true
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            TestData.USER_READONLY, tenant, firm, "viewer@t.test", "ACTIVE"
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            TestData.USER_READONLY, "94222222-2222-2222-2222-222222222222"
        )
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun seedDocument(documentId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, storage_key, original_name, deleted_at) " +
                "VALUES (?, ?, ?, ?, ?, NULL)",
            documentId, tenant, firm, "$tenant/$firm/$documentId.pdf", "report.pdf"
        )
    }

    private fun seedClient(clientId: String, name: String) {
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            clientId, tenant, firm, name, "{'a@b.co'}", "W1A 1AA", "{}"
        )
    }

    private fun enqueue(documentId: String) {
        TenantContext.set(tenant, firm)
        try {
            queue.upsertIfOpen(
                documentId = documentId, tenantId = tenant, firmId = firm,
                originalFilename = "report.pdf",
                documentType = "BANK_STATEMENT", category = "SOURCE_FINANCIAL_RECORDS",
                metadataJson = """{"financialYear":"2024/25"}""",
                classificationConfidence = 0.98, clientMatchingConfidence = 0.60,
                suggestedClientId = TestData.CLIENT_A,
                reviewReason = "REVIEW_REQUIRED: LOW_MATCHING_CONFIDENCE"
            )
        } finally {
            TenantContext.clear()
        }
    }

    private fun auditCount(action: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action)["n"] as Number).toInt()

    private fun queueRow(documentId: String): DocumentReviewQueueStore.QueueRow? {
        TenantContext.set(tenant, firm)
        return try {
            queue.byDocument(documentId, tenant, firm)
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `a valid bulk assignment corrects every item and preserves the original snapshot`() {
        seedDocument(TestData.DOC3)
        seedDocument(TestData.DOC4)
        seedDocument(TestData.DOC5)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co")
        enqueue(TestData.DOC3)
        enqueue(TestData.DOC4)
        enqueue(TestData.DOC5)

        val outcomes = service.bulkAssign(
            tenant, firm, TestData.USER_ADMIN,
            mapOf(
                TestData.DOC3 to ReviewQueueService.BulkAssignment(assignedClientId = TestData.CLIENT_B),
                TestData.DOC4 to ReviewQueueService.BulkAssignment(assignedCategory = "COMPLIANCE_OUTPUTS"),
                TestData.DOC5 to ReviewQueueService.BulkAssignment(
                    assignedClientId = TestData.CLIENT_B,
                    assignedCategory = "COMPLIANCE_OUTPUTS"
                )
            ),
            notes = "bulk correction pass"
        )

        assertEquals(3, outcomes.size)
        assertTrue(outcomes.all { it.success }, "all valid items apply: ${outcomes.map { it.error }}")

        val r3 = queueRow(TestData.DOC3)!!
        assertEquals(ReviewStatus.CORRECTED, r3.status)
        assertEquals(TestData.CLIENT_B, r3.assignedClientId, "the assigned client is persisted")
        assertEquals("BANK_STATEMENT", r3.documentType, "the original snapshot is preserved (not overwritten)")

        val r5 = queueRow(TestData.DOC5)!!
        assertEquals(TestData.CLIENT_B, r5.assignedClientId)
        assertEquals("COMPLIANCE_OUTPUTS", r5.assignedCategory)

        // The trail: one decision event per item + one bulk event.
        assertEquals(3, auditCount("document_review.corrected"))
        assertEquals(1, auditCount("document_review.bulk_assigned"))
    }

    @Test
    fun `partial failures are isolated — valid items still apply, failed ones are reported`() {
        seedDocument(TestData.DOC3)
        seedDocument(TestData.DOC4)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co")
        enqueue(TestData.DOC3)
        enqueue(TestData.DOC4)

        val outcomes = service.bulkAssign(
            tenant, firm, TestData.USER_ADMIN,
            mapOf(
                // Valid: a live client of this firm.
                TestData.DOC3 to ReviewQueueService.BulkAssignment(assignedClientId = TestData.CLIENT_B),
                // Invalid: a client id that is not a live client of this firm
                // (fail-closed — the cross-firm id is rejected, not guessed).
                TestData.DOC4 to ReviewQueueService.BulkAssignment(
                    assignedClientId = "00000000-0000-0000-0000-00000000dead")
            )
        )

        val byDoc = outcomes.associateBy { it.documentId }
        assertTrue(byDoc[TestData.DOC3]!!.success, "the valid item applies")
        val bad = byDoc[TestData.DOC4]!!
        assertTrue(!bad.success, "the cross-firm / unknown client is rejected")
        assertTrue(bad.error!!.contains("not a live client"), "the reason is reported: ${bad.error}")
        // The failed item stayed OPEN (its decision was not half-applied):
        val r4 = queueRow(TestData.DOC4)!!
        assertEquals(ReviewStatus.PENDING, r4.status)
        assertNull(r4.assignedClientId, "the invalid client was never persisted (no incorrect reassignment)")
        assertEquals(ReviewStatus.CORRECTED, queueRow(TestData.DOC3)!!.status)
        assertEquals(1, auditCount("document_review.bulk_assigned"))
    }

    @Test
    fun `already-decided items are refused in a bulk call (never re-opened)`() {
        seedDocument(TestData.DOC3)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co")
        enqueue(TestData.DOC3)

        // Decide it first (single-doc path), then try to bulk-reassign it.
        service.decide(tenant, firm, TestData.DOC3, ReviewStatus.APPROVED, TestData.USER_ADMIN)
        val outcomes = service.bulkAssign(
            tenant, firm, TestData.USER_ADMIN,
            mapOf(TestData.DOC3 to ReviewQueueService.BulkAssignment(assignedClientId = TestData.CLIENT_B))
        )
        val o = outcomes.single()
        assertTrue(!o.success, "an APPROVED item cannot be re-opened by a bulk call")
        assertTrue(o.error!!.contains("not open"), "the reason is the state error: ${o.error}")
        assertEquals(ReviewStatus.APPROVED, queueRow(TestData.DOC3)!!.status)
    }

    @Test
    fun `a reviewer without decide rights is rejected before any item is touched`() {
        seedDocument(TestData.DOC3)
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co")
        enqueue(TestData.DOC3)

        // USER_READONLY holds only client_file:read → requireDecider refuses.
        assertThrows<UnauthorizedReviewerException> {
            service.bulkAssign(
                tenant, firm, TestData.USER_READONLY,
                mapOf(TestData.DOC3 to ReviewQueueService.BulkAssignment(assignedClientId = TestData.CLIENT_B))
            )
        }
        assertEquals(ReviewStatus.PENDING, queueRow(TestData.DOC3)!!.status, "nothing was touched")
        assertEquals(0, auditCount("document_review.bulk_assigned"))
    }
}
