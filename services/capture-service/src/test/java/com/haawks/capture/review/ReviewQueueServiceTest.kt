package com.haawks.capture.review

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.support.TestData
import com.haawks.capture.store.DocumentReviewQueueStore
import com.haawks.capture.store.InvalidReviewStateException
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * The Review Queue operations (§5) + the security gates (§7/§8) against a
 * real (H2) DB, driving [ReviewQueueService].
 *
 * §8 review-queue scenarios: enter → retrieve pending → view details →
 * approve → correct client → correct classification → reject → audit history
 * → duplicate events safe.
 *
 * §8 security scenarios: cross-tenant, cross-firm, unauthorized staff
 * (read-only vs write), missing tenant context, invalid client assignment.
 *
 * The pipeline-enter path (§8 "enter") is covered by
 * [com.haawks.capture.ConfidenceEvaluationPipelineTest]; here the queue rows
 * are seeded directly through [DocumentReviewQueueStore.upsertIfOpen] — the
 * SAME method the confidence stage calls, so no pipeline is duplicated.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class ReviewQueueServiceTest {

    @Autowired private lateinit var service: ReviewQueueService
    @Autowired private lateinit var queue: DocumentReviewQueueStore
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.client_file_grants")
        jdbc.update("DELETE FROM tenant_common.work_group_members")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("INSERT INTO tenant_common.client_files (id,tenant_id,firm_id,client_id,matter_ref,name,status) VALUES (?,?,?,?,'DEFAULT','Review','ACTIVE')",
            TestData.CLIENT_FILE, TestData.TENANT, TestData.FIRM, TestData.CLIENT_A)
        for (doc in listOf(TestData.DOC, TestData.OTHER_DOC)) {
            jdbc.update("INSERT INTO tenant_common.files (id,tenant_id,firm_id,client_file_id,storage_key,original_name) VALUES (?,?,?,?,?,'doc.pdf')",
                doc, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, doc)
        }
        for (user in listOf(TestData.USER_STAFF, TestData.USER_READONLY, "93777777-7777-7777-7777-777777777777")) {
            jdbc.update("INSERT INTO tenant_common.client_file_grants (id,tenant_id,firm_id,user_id,client_file_id,permission) VALUES (?,?,?,?,?,?)",
                java.util.UUID.randomUUID().toString(), TestData.TENANT, TestData.FIRM, user, TestData.CLIENT_FILE,
                if (user == TestData.USER_READONLY) "read" else "write")
        }
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")
        jdbc.update("DELETE FROM tenant_common.clients")
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    // ── seeding: team members + roles (the capability vocabulary, V23/V30) ─

    private fun seedRole(roleId: String, firm: String, name: String, perms: String) {
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            roleId, firm, name, perms, true
        )
    }

    private fun seedUser(
        userId: String, firm: String, roleId: String?,
        tenant: String = TestData.TENANT, status: String = "ACTIVE"
    ) {
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            userId, tenant, firm, "u-$userId@haawks.test", status
        )
        if (roleId != null) {
            jdbc.update(
                "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)", userId, roleId
            )
        }
    }

    /** The standard firm staff set: admin (`*`), writer (client_file:write), read-only. */
    private fun seedStandardTeam() {
        seedRole(TestData.ROLE_ADMIN, TestData.FIRM, "FIRM_ADMIN", """["*"]""")
        seedRole(TestData.ROLE_STAFF, TestData.FIRM, "STAFF", """["client_file:read","client_file:preview","client_file:download","client_file:write"]""")
        seedRole(TestData.ROLE_READONLY, TestData.FIRM, "READ_ONLY", """["client_file:read"]""")
        seedUser(TestData.USER_ADMIN, TestData.FIRM, TestData.ROLE_ADMIN)
        seedUser(TestData.USER_STAFF, TestData.FIRM, TestData.ROLE_STAFF)
        seedUser(TestData.USER_READONLY, TestData.FIRM, TestData.ROLE_READONLY)
    }

    private fun seedClient(id: String, name: String, firm: String = TestData.FIRM) {
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?,?,?,?,?,?,?)",
            id, TestData.TENANT, firm, name, "{'accounts@abc.co.uk'}", "W1A 1AA", "{}"
        )
    }

    private fun enqueue(documentId: String, firm: String = TestData.FIRM) {
        TenantContext.set(TestData.TENANT, firm)
        try {
            queue.upsertIfOpen(
                documentId = documentId, tenantId = TestData.TENANT, firmId = firm,
                originalFilename = "statement-2026-01.pdf",
                documentType = "BANK_STATEMENT", category = "SOURCE_FINANCIAL_RECORDS",
                metadataJson = """{"companyName":"ABC Limited"}""",
                classificationConfidence = 0.98, clientMatchingConfidence = 0.70,
                suggestedClientId = TestData.CLIENT_A,
                reviewReason = "REVIEW_REQUIRED: LOW_MATCHING_CONFIDENCE: 0.70 < auto floor 0.95"
            )
        } finally {
            TenantContext.clear()
        }
    }

    private fun auditCount(action: String, firm: String = TestData.FIRM): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ? AND firm_id = ?",
            action, firm
        )["n"] as Number).toInt()

    // ── 1. enter + retrieve pending + view details ─────────────────────────

    @Test
    fun `an enqueued item appears on the firm's pending worklist with full detail`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        val pending = service.pending(TestData.TENANT, TestData.FIRM, TestData.USER_READONLY)
        assertEquals(1, pending.size)
        assertEquals(TestData.DOC, pending.single().documentId)
        assertEquals(ReviewStatus.PENDING, pending.single().status)

        val detail = service.viewDetail(TestData.TENANT, TestData.FIRM, TestData.DOC, TestData.USER_READONLY)
        assertEquals("statement-2026-01.pdf", detail.queue.originalFilename)
        assertEquals("BANK_STATEMENT", detail.queue.documentType)
        assertEquals("SOURCE_FINANCIAL_RECORDS", detail.queue.category)
        assertEquals(TestData.CLIENT_A, detail.queue.suggestedClientId)
        assertNotNull(detail.queue.enqueuedAt)
        assertEquals(0.7, detail.queue.clientMatchingConfidence)
        assertEquals(0.98, detail.queue.classificationConfidence)
    }

    // ── 2. approve ─────────────────────────────────────────────────────────

    @Test
    fun `a reviewer approves an open item and the decision is recorded and sealed`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        val row = service.decide(
            tenantId = TestData.TENANT, firmId = TestData.FIRM, documentId = TestData.DOC,
            decision = ReviewStatus.APPROVED, reviewerUserId = TestData.USER_STAFF,
            notes = "confirmed as ABC's statement"
        )
        assertEquals(ReviewStatus.APPROVED, row.status)
        assertEquals(TestData.USER_STAFF, row.reviewerUserId)
        assertEquals("confirmed as ABC's statement", row.reviewNotes)
        assertNotNull(row.reviewedAt)

        val actions = jdbc.queryForList(
            "SELECT action FROM tenant_common.audit_events WHERE firm_id = ? ORDER BY occurred_at",
            String::class.java, TestData.FIRM
        )
        assertTrue(actions.contains("document_review.approved"), "the decision is sealed into the audit chain")
    }

    // ── 3. correct the client assignment ───────────────────────────────────

    @Test
    fun `a reviewer assigns the correct existing client as a CORRECTED decision`() {
        seedStandardTeam()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co")
        enqueue(TestData.DOC)

        val row = service.decide(
            tenantId = TestData.TENANT, firmId = TestData.FIRM, documentId = TestData.DOC,
            decision = ReviewStatus.CORRECTED, reviewerUserId = TestData.USER_ADMIN,
            assignedClientId = TestData.CLIENT_B,
            notes = "actually Other Co's document"
        )
        assertEquals(ReviewStatus.CORRECTED, row.status)
        assertEquals(TestData.CLIENT_B, row.assignedClientId, "the corrected client is recorded on the row")
        // The decision is sealed AND the client reassignment (a CORRECTED
        // decision that points at a DIFFERENT client than the pipeline
        // suggested) gets its own first-class event (§11 "client
        // reassignment"):
        val actions = auditActions()
        assertTrue(actions.contains("document_review.corrected"))
        assertTrue(actions.contains("document_review.client_reassigned"))
    }

    // ── 4. correct the classification ──────────────────────────────────────

    @Test
    fun `a reviewer corrects the category and type as a CORRECTED decision`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        // A COMPATIBLE pair: the type's canonical taxonomy category must
        // equal the assigned category (PRD v7 §8.2 — VAT_RETURN lives in
        // COMPLIANCE_OUTPUTS in the DocumentType enum).
        val row = service.decide(
            tenantId = TestData.TENANT, firmId = TestData.FIRM, documentId = TestData.DOC,
            decision = ReviewStatus.CORRECTED, reviewerUserId = TestData.USER_ADMIN,
            assignedDocumentType = "VAT_RETURN", assignedCategory = "COMPLIANCE_OUTPUTS"
        )
        assertEquals(ReviewStatus.CORRECTED, row.status)
        assertEquals("VAT_RETURN", row.assignedDocumentType)
        assertEquals("COMPLIANCE_OUTPUTS", row.assignedCategory)
    }

    @Test
    fun `an incompatible category and document type pair is rejected`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        // INVOICE belongs to SOURCE_FINANCIAL_RECORDS (the enum's taxonomy)
        // — pairing it with COMPLIANCE_OUTPUTS is an invalid combination and
        // must 400 (service level: IllegalArgumentException) with a helpful
        // message listing the valid types for that category.
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.decide(
                TestData.TENANT, TestData.FIRM, TestData.DOC,
                ReviewStatus.CORRECTED, TestData.USER_ADMIN,
                assignedDocumentType = "INVOICE", assignedCategory = "COMPLIANCE_OUTPUTS"
            )
        }
        assertTrue(ex.message!!.contains("belongs to category"))
        assertTrue(ex.message!!.contains("INVOICE"))
        // Fail-closed: the item stays open and nothing was sealed.
        assertEquals(ReviewStatus.PENDING, queue.byDocumentScoped(TestData.DOC).status, "the item is untouched")
        assertEquals(0, auditCount("document_review.corrected"))
    }

    @Test
    fun `a category-only correction stays valid against a foreign snapshot type`() {
        // Category-only corrections are a single-field correction: the row's
        // snapshot type is NOT re-paired with the new category (the bulk-
        // assign workflow depends on this — it assigns categories without
        // touching types). The filing stage resolves folder names from each
        // field independently and tolerates a pre-existing mismatch.
        seedStandardTeam()
        enqueue(TestData.DOC) // snapshot: BANK_STATEMENT / SOURCE_FINANCIAL_RECORDS

        val row = service.decide(
            TestData.TENANT, TestData.FIRM, TestData.DOC,
            ReviewStatus.CORRECTED, TestData.USER_ADMIN,
            assignedCategory = "COMPLIANCE_OUTPUTS"
        )
        assertEquals("COMPLIANCE_OUTPUTS", row.assignedCategory)
        assertNull(row.assignedDocumentType, "a category-only correction records no type")
    }

    @Test
    fun `an invented document type or category is rejected`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        val badType = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.decide(
                TestData.TENANT, TestData.FIRM, TestData.DOC,
                ReviewStatus.CORRECTED, TestData.USER_ADMIN,
                assignedDocumentType = "MYSTERY_TYPE"
            )
        }
        assertTrue(badType.message!!.contains("not a known document type"))

        val badCat = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.decide(
                TestData.TENANT, TestData.FIRM, TestData.DOC,
                ReviewStatus.CORRECTED, TestData.USER_ADMIN,
                assignedCategory = "NOT_A_CATEGORY"
            )
        }
        assertTrue(badCat.message!!.contains("9 PRD categories"))
    }

    @Test
    fun `a CORRECTED decision without any correction is refused`() {
        seedStandardTeam()
        enqueue(TestData.DOC)
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.CORRECTED, TestData.USER_ADMIN)
        }
        assertTrue(ex.message!!.contains("must carry a correction"))
    }

    // ── 5. reject ──────────────────────────────────────────────────────────

    @Test
    fun `a reviewer can reject an item with notes`() {
        seedStandardTeam()
        enqueue(TestData.DOC)
        val row = service.decide(
            tenantId = TestData.TENANT, firmId = TestData.FIRM, documentId = TestData.DOC,
            decision = ReviewStatus.REJECTED, reviewerUserId = TestData.USER_ADMIN,
            notes = "not a valid record for this client"
        )
        assertEquals(ReviewStatus.REJECTED, row.status)
        assertEquals("not a valid record for this client", row.reviewNotes)
    }

    // ── 6. claim (PENDING → IN_REVIEW) ─────────────────────────────────────

    @Test
    fun `a reviewer claims a pending item and it becomes IN_REVIEW`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        val row = service.claim(TestData.TENANT, TestData.FIRM, TestData.DOC, TestData.USER_STAFF)
        assertEquals(ReviewStatus.IN_REVIEW, row.status)
        assertEquals(TestData.USER_STAFF, row.reviewerUserId)
        assertEquals(1, auditCount("document_review.claimed"))
    }

    // ── 7. audit history of decisions ──────────────────────────────────────

    @Test
    fun `the firm's review decisions are retrievable as audit history`() {
        seedStandardTeam()
        enqueue(TestData.DOC)
        enqueue(TestData.OTHER_DOC)
        service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_ADMIN)
        service.decide(TestData.TENANT, TestData.FIRM, TestData.OTHER_DOC, ReviewStatus.REJECTED, TestData.USER_STAFF, notes = "dup")

        val history = service.reviewHistory(TestData.TENANT, TestData.FIRM)
        assertTrue(history.size >= 2)
        val actions = history.map { it["action"] as String }
        assertTrue(actions.contains("document_review.approved"))
        assertTrue(actions.contains("document_review.rejected"))
        // Newest-first ordering: chain_seq strictly decreasing.
        val seqs = history.map { it["chainSeq"] as Long }
        assertTrue(seqs.zipWithNext().all { (a, b) -> a > b }, "history is newest-first by chain_seq")
    }

    // ── 8. guarded state transitions (a decided item is final) ────────────

    @Test
    fun `a decided item cannot be claimed or re-decided`() {
        seedStandardTeam()
        enqueue(TestData.DOC)
        service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_ADMIN)

        val claimEx = org.junit.jupiter.api.Assertions.assertThrows(InvalidReviewStateException::class.java) {
            service.claim(TestData.TENANT, TestData.FIRM, TestData.DOC, TestData.USER_ADMIN)
        }
        assertTrue(claimEx.message!!.contains("not PENDING"))

        val decideEx = org.junit.jupiter.api.Assertions.assertThrows(InvalidReviewStateException::class.java) {
            service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.REJECTED, TestData.USER_ADMIN)
        }
        assertTrue(decideEx.message!!.contains("not open"))

        // The first decision stands.
        val row = queue.byDocumentScoped(TestData.DOC)
        assertEquals(ReviewStatus.APPROVED, row.status)
    }

    @Test
    fun `an enqueued item is not lost when the event duplicates`() {
        seedStandardTeam()
        enqueue(TestData.DOC)
        enqueue(TestData.DOC) // replayed event, still PENDING → refresh, no duplicate
        assertEquals(1, jdbc.queueCount(TestData.DOC))
    }

    @Test
    fun `viewing a missing queue item throws a not-found`() {
        seedStandardTeam()
        val ex = org.junit.jupiter.api.Assertions.assertThrows(QueueItemNotFoundException::class.java) {
            service.viewDetail(TestData.TENANT, TestData.FIRM, TestData.OTHER_DOC, TestData.USER_ADMIN)
        }
        assertTrue(ex.message!!.contains(TestData.OTHER_DOC))
    }

    // ── 9. security: capability gates ──────────────────────────────────────

    @Test
    fun `a read-only staff can view but not decide`() {
        seedStandardTeam()
        enqueue(TestData.DOC)

        // Read works (client_file:read is a read capability):
        assertEquals(TestData.DOC, service.pending(TestData.TENANT, TestData.FIRM, TestData.USER_READONLY).single().documentId)

        // Decide is refused, and the refusal is audited:
        val ex = org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedReviewerException::class.java) {
            service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_READONLY)
        }
        assertEquals(1, auditCount("document_review.denied"))
        assertEquals(ReviewStatus.PENDING, queue.byDocumentScoped(TestData.DOC).status, "the item is untouched")
    }

    @Test
    fun `a user without any review capability cannot even list the queue`() {
        seedRole(TestData.ROLE_READONLY, TestData.FIRM, "NO_CAPS", """["documents:preview"]""")
        seedUser(TestData.USER_READONLY, TestData.FIRM, TestData.ROLE_READONLY)
        enqueue(TestData.DOC)

        val ex = org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedReviewerException::class.java) {
            service.pending(TestData.TENANT, TestData.FIRM, TestData.USER_READONLY)
        }
        assertTrue(ex.message!!.contains(TestData.USER_READONLY))
    }

    // ── 9b. General Inbox tier (files.client_file_id IS NULL) ─────────────
    // Regression: the review-queue listing/object-tier gate scoped rows to
    // the reviewer's GRANTED client files only — a General Inbox document
    // (client_file_id IS NULL) could never match that IN clause, so the
    // REVIEW_REQUIRED / UNMATCHED items every inbox upload flows into were
    // invisible in the staff worklist for any grant-scoped reviewer, even
    // though they sat in the same firm's General Inbox tray. The inbox tier
    // is FIRM-LEVEL (no object grant applies — the inbox model the tray
    // enforces is capability + firm ownership), so grant-scoped reviewers
    // must see their firm's inbox rows with or without client-file grants.

    /** A read-capable staff member of the firm with ZERO client-file grants
     *  (permittedFiles → empty map → the empty-set branch of the store). */
    private fun seedNoGrantReader(userId: String) {
        seedRole("94555555-5555-5555-5555-555555555555", TestData.FIRM, "INBOX_READER", """["client_file:read"]""")
        seedUser(userId, TestData.FIRM, "94555555-5555-5555-5555-555555555555")
    }

    private fun seedInboxDocument(documentId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id,tenant_id,firm_id,client_file_id,storage_key,original_name) " +
                "VALUES (?,?,?,?,?,?)",
            documentId, TestData.TENANT, TestData.FIRM, null, "inbox-key", "inbox-statement.pdf"
        )
    }

    @Test
    fun `a grant-scoped reviewer with no client-file grants sees General Inbox items in the worklist`() {
        seedNoGrantReader("99666666-6666-6666-6666-666666666666")
        val reader = "99666666-6666-6666-6666-666666666666"
        seedInboxDocument(TestData.DOC_INBOX)
        enqueue(TestData.DOC_INBOX)

        val pending = service.pending(TestData.TENANT, TestData.FIRM, reader)
        assertEquals(listOf(TestData.DOC_INBOX), pending.map { it.documentId },
            "the firm's General Inbox queue row is firm-level — a zero-grant read-capable reviewer must see it")

        val page = service.listPage(TestData.TENANT, TestData.FIRM, reader)
        assertEquals(1, page.total)
        assertEquals(TestData.DOC_INBOX, page.rows.single().documentId)
    }

    @Test
    fun `a grant-scoped reviewer sees inbox items ALONGSIDE their granted client-file items`() {
        seedStandardTeam() // USER_READONLY: client_file:read + a grant on TestData.CLIENT_FILE
        enqueue(TestData.DOC)                    // client-file document (on the granted file)
        seedInboxDocument(TestData.DOC_INBOX)
        enqueue(TestData.DOC_INBOX)

        val pending = service.pending(TestData.TENANT, TestData.FIRM, TestData.USER_READONLY)
        assertEquals(setOf(TestData.DOC, TestData.DOC_INBOX), pending.map { it.documentId }.toSet(),
            "granted client-file rows AND firm-level inbox rows are both visible to the same reviewer")
    }

    @Test
    fun `a grant-scoped reviewer can view a General Inbox queue item in detail`() {
        seedNoGrantReader("99777777-7777-7777-7777-777777777777")
        val reader = "99777777-7777-7777-7777-777777777777"
        seedInboxDocument(TestData.DOC_INBOX)
        enqueue(TestData.DOC_INBOX)

        // The detail path (checkDocument) must NOT 404 an inbox item for a
        // zero-grant read-capable reviewer — the inbox has no client file to
        // gate on; the review capability is its boundary.
        val detail = service.viewDetail(TestData.TENANT, TestData.FIRM, TestData.DOC_INBOX, reader)
        assertEquals(TestData.DOC_INBOX, detail.queue.documentId)
    }

    @Test
    fun `an inbox item is NOT visible to a reviewer without any review capability`() {
        seedRole(TestData.ROLE_READONLY, TestData.FIRM, "NO_CAPS", """["documents:preview"]""")
        seedUser(TestData.USER_READONLY, TestData.FIRM, TestData.ROLE_READONLY)
        seedInboxDocument(TestData.DOC_INBOX)
        enqueue(TestData.DOC_INBOX)

        // The capability gate still stands — inbox visibility is NOT a hole
        // for capability-less users.
        assertThrows(UnauthorizedReviewerException::class.java) {
            service.pending(TestData.TENANT, TestData.FIRM, TestData.USER_READONLY)
        }
    }

    @Test
    fun `another firm's reviewer never sees this firm's inbox items`() {
        seedStandardTeam()
        seedRole(TestData.ROLE_ADMIN_XFIRM, TestData.OTHER_FIRM, "FIRM_ADMIN", """["*"]""")
        seedUser(TestData.USER_XFIRM, TestData.OTHER_FIRM, TestData.ROLE_ADMIN_XFIRM)
        seedInboxDocument(TestData.DOC_INBOX)
        enqueue(TestData.DOC_INBOX) // lands in TestData.FIRM's queue

        // The other-firm admin (wildcard `*` — so fileScope is 1=1 on their
        // listing) sees THEIR firm's empty queue; this firm's inbox row must
        // not leak across firms even though the inbox tier is firm-level.
        val other = service.pending(TestData.TENANT, TestData.OTHER_FIRM, TestData.USER_XFIRM)
        assertTrue(other.none { it.documentId == TestData.DOC_INBOX },
            "another firm's inbox rows are never visible across firms")
    }

    @Test
    fun `a role stored only in the users role_id column passes the capability gate`() {
        // Regression (Sprint 4): production stores a member's role on
        // `users.role_id` — TeamService.changeMemberRole updates that column
        // and identity-service mints the JWT `perms` claim from it; NOTHING
        // in production writes the `user_roles` table. The read gate must
        // honour `users.role_id` as a capability source too, or every real
        // user 403s on the review queue.
        seedRole(
            TestData.ROLE_STAFF, TestData.FIRM, "STAFF",
            """["client_file:read","client_file:preview","client_file:download","client_file:write"]"""
        )
        val roleIdUser = "93777777-7777-7777-7777-777777777777"
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status, role_id) VALUES (?,?,?,?,?,?)",
            roleIdUser, TestData.TENANT, TestData.FIRM, "u-roleid@haawks.test", "ACTIVE", TestData.ROLE_STAFF
        )
        assertEquals(0, (jdbc.queryForMap("SELECT count(*) AS n FROM tenant_common.user_roles")["n"] as Number).toInt())
        enqueue(TestData.DOC)

        val pending = service.pending(TestData.TENANT, TestData.FIRM, roleIdUser)
        assertEquals(1, pending.size)
        assertEquals(TestData.DOC, pending.single().documentId)
    }

    @Test
    fun `an inactive or deleted user has no capabilities`() {
        seedStandardTeam()
        // USER_STAFF exists as ACTIVE with write caps; make an INACTIVE twin:
        seedUser(TestData.USER_INACTIVE, TestData.FIRM, TestData.ROLE_STAFF, status = "INACTIVE")
        enqueue(TestData.DOC)

        val ex = org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedReviewerException::class.java) {
            service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_INACTIVE)
        }
        assertNotNull(ex)
    }

    // ── 10. security: cross-firm / cross-tenant / missing context / bad client ─

    @Test
    fun `another firm's reviewer cannot read or act on this firm's queue`() {
        seedStandardTeam()
        // A user in the SAME tenant but a DIFFERENT firm holds that firm's admin role
        // (a distinct role id so the seed does not collide on the PK).
        seedRole(TestData.ROLE_ADMIN_XFIRM, TestData.OTHER_FIRM, "FIRM_ADMIN", """["*"]""")
        seedUser(TestData.USER_XFIRM, TestData.OTHER_FIRM, TestData.ROLE_ADMIN_XFIRM)
        enqueue(TestData.DOC)

        // The cross-firm user sees THEIR firm's (empty) queue, never this one:
        val other = service.pending(TestData.TENANT, TestData.OTHER_FIRM, TestData.USER_XFIRM)
        assertTrue(other.isEmpty(), "another firm's item is invisible across firms")

        // Acting on THIS firm's document is refused: the user holds no
        // capability in this firm (their `*` belongs to OTHER_FIRM's roles).
        val ex = org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedReviewerException::class.java) {
            service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_XFIRM)
        }
        assertNotNull(ex)
        assertEquals(ReviewStatus.PENDING, queue.byDocumentScoped(TestData.DOC).status)
    }

    @Test
    fun `a user from another tenant is invisible to the firm's permission check`() {
        seedStandardTeam()
        // A same-CATALOG user in the OTHER tenant — must not leak capabilities:
        // the permission query scopes on the acting tenant explicitly, so
        // another tenant's user row (even with `*`) is invisible here.
        seedRole(TestData.ROLE_ADMIN_XFIRM, TestData.FIRM, "FIRM_ADMIN-X", """["*"]""")
        seedUser(TestData.USER_XTENANT, TestData.FIRM, TestData.ROLE_ADMIN_XFIRM, tenant = TestData.OTHER_TENANT)
        enqueue(TestData.DOC)

        val ex = org.junit.jupiter.api.Assertions.assertThrows(UnauthorizedReviewerException::class.java) {
            service.decide(TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.APPROVED, TestData.USER_XTENANT)
        }
        assertNotNull(ex, "the cross-tenant user row is scoped out (explicit tenant_id in the WHERE clause)")
    }

    @Test
    fun `an invalid or cross-firm client assignment is rejected`() {
        seedStandardTeam()
        seedClient(TestData.CLIENT_A, "ABC Limited")
        seedClient(TestData.CLIENT_B, "Other Co", firm = TestData.OTHER_FIRM) // other firm's client
        enqueue(TestData.DOC)

        val unknown = org.junit.jupiter.api.Assertions.assertThrows(InvalidClientAssignmentException::class.java) {
            service.decide(
                TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.CORRECTED,
                TestData.USER_ADMIN, assignedClientId = TestData.CLIENT_C // does not exist
            )
        }
        assertTrue(unknown.message!!.contains("not a live client"))

        val crossFirm = org.junit.jupiter.api.Assertions.assertThrows(InvalidClientAssignmentException::class.java) {
            service.decide(
                TestData.TENANT, TestData.FIRM, TestData.DOC, ReviewStatus.CORRECTED,
                TestData.USER_ADMIN, assignedClientId = TestData.CLIENT_B // another firm's client
            )
        }
        assertTrue(crossFirm.message!!.contains("not a live client of this firm"))

        assertEquals(ReviewStatus.PENDING, queue.byDocumentScoped(TestData.DOC).status, "nothing was recorded")
    }

    @Test
    fun `a missing tenant context is fail-closed`() {
        TenantContext.clear()
        // requireTenant() uses require() → IllegalArgumentException.
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            queue.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM)
        }
        assertTrue(ex.message!!.contains("no acting tenant bound"))
    }

    @Test
    fun `a store write for another tenant is refused at the boundary`() {
        // Acting as TENANT but writing OTHER_TENANT's row: the store refuses.
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            queue.upsertIfOpen(
                documentId = TestData.DOC, tenantId = TestData.OTHER_TENANT, firmId = TestData.FIRM,
                originalFilename = null, documentType = null, category = null,
                metadataJson = "{}", classificationConfidence = null, clientMatchingConfidence = null,
                suggestedClientId = null, reviewReason = null
            )
        }
        assertTrue(ex.message!!.contains("refusing to mix tenants"))
        TenantContext.clear()
        assertEquals(0, jdbc.queueCountTenant(TestData.OTHER_TENANT), "no cross-tenant row was created")
    }

    // ── tiny helpers ────────────────────────────────────────────────────────

    private fun auditActions(firm: String = TestData.FIRM): List<String?> =
        jdbc.queryForList(
            "SELECT action FROM tenant_common.audit_events WHERE firm_id = ? ORDER BY occurred_at, id",
            String::class.java, firm
        )

    private fun DocumentReviewQueueStore.byDocumentScoped(documentId: String): DocumentReviewQueueStore.QueueRow {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try { byDocument(documentId, TestData.TENANT, TestData.FIRM)!! } finally { TenantContext.clear() }
    }

    private fun JdbcTemplate.queueCount(documentId: String): Int =
        (queryForMap("SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE document_id = ?", documentId)["n"] as Number).toInt()

    private fun JdbcTemplate.queueCountTenant(tenantId: String): Int =
        (queryForMap("SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE tenant_id = ?", tenantId)["n"] as Number).toInt()
}
