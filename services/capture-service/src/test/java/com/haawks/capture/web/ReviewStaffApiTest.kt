package com.haawks.capture.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.haawks.capture.store.DocumentReviewQueueStore
import com.haawks.capture.support.TestData
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext

/**
 * D-003: the staff REST facade, exercised end-to-end over MockMvc against
 * the ACTUAL service graph (real H2, real [ReviewQueueService] /
 * [CorrectionService] / [FilingService] beans, real [JwtContextFilter]).
 *
 * The filter is exercised for real: every request carries a Bearer token
 * minted with the test `identity.jwt-secret` — the same HMAC secret every
 * service verifies — so a green run proves the tenant/firm binding comes
 * from the verified token, never from client headers.
 *
 * Boot 4 modularised the test-autoconfigure annotations (`AutoConfigureMockMvc`
 * is no longer on this classpath), so the MockMvc is built straight from the
 * test's [WebApplicationContext] — with addFilters=true (the default) that
 * includes the registered [JwtContextFilter].
 */
@SpringBootTest(
    properties = [
        "spring.profiles.active=test",
        "identity.jwt-secret=test-facade-secret",
        // Keep this test focused on the explicit staff filing endpoint.
        "haawks.capture.filing.auto-file-enabled=false"
    ]
)
class ReviewStaffApiTest {

    @Autowired private lateinit var webAppContext: WebApplicationContext
    @Autowired private lateinit var jwtFilter: JwtContextFilter
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var queue: DocumentReviewQueueStore

    /**
     * The MockMvc is built from the test's [WebApplicationContext] and the
     * ACTUAL [JwtContextFilter] bean is added explicitly — in the Boot 4
     * MOCK web environment a plain `@Component` filter is not necessarily
     * registered into the mock servlet context, so adding it here is both
     * deterministic and what exercises the real filter chain.
     *
     * (The `addFilters` call is on a generic Java builder; it is issued as a
     * statement, not chained, because chaining breaks Kotlin's type inference
     * on the `<T extends Builder> T` signature.)
     */
    private val mockMvc: MockMvc by lazy {
        val builder: DefaultMockMvcBuilder = MockMvcBuilders.webAppContextSetup(webAppContext)
        builder.addFilters<DefaultMockMvcBuilder>(jwtFilter)
        builder.build()
    }

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    private fun token(user: String, firmId: String = firm): String =
        JWT.create()
            .withIssuer("haawks-identity")
            .withSubject(user)
            .withClaim("tid", tenant)
            .withClaim("fid", firmId)
            .withClaim("role_name", if (user == TestData.USER_STAFF) "STAFF" else "FIRM_ADMIN")
            .sign(Algorithm.HMAC256("test-facade-secret"))

    // ── seeding (same shape as ReviewQueueFilingIntegrationTest) ─────────

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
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

        seedRole(TestData.ROLE_ADMIN, "FIRM_ADMIN", """["*"]""")
        seedUser(TestData.USER_ADMIN, TestData.ROLE_ADMIN)
        seedRole(TestData.ROLE_READONLY, "READ_ONLY", """["client_file:read"]""")
        seedUser(TestData.USER_READONLY, TestData.ROLE_READONLY)

        seedDocument(TestData.DOC)
        jdbc.update("INSERT INTO tenant_common.client_file_grants (id,tenant_id,firm_id,user_id,client_file_id,permission) VALUES (?,?,?,?,?,'read')",
            java.util.UUID.randomUUID().toString(), tenant, firm, TestData.USER_READONLY, TestData.CLIENT_FILE)
        jdbc.update("UPDATE tenant_common.files SET client_file_id=? WHERE id=?", TestData.CLIENT_FILE, TestData.DOC)
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
    }

    private fun seedRole(roleId: String, name: String, permissions: String) {
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            roleId, firm, name, permissions, true
        )
    }

    private fun seedUser(userId: String, roleId: String, status: String = "ACTIVE") {
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            userId, tenant, firm, "$userId@t.test", status
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            userId, roleId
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

    private fun enqueue(documentId: String, suggestedClientId: String?, metadataJson: String = """{"financialYear":"2024/25"}""") {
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

    private fun seedConfidence(documentId: String) {
        val result = """
            {"documentId":"$documentId",
             "confidenceEvaluation":{"classificationConfidence":0.98,
                "clientMatchingConfidence":0.70,
                "overallDecision":"REVIEW_REQUIRED",
                "reasons":["LOW_MATCHING_CONFIDENCE"]},
             "evidence":{"classificationStatus":"CLASSIFIED","matchingStatus":"AMBIGUOUS",
                "ocrQuality":null,"metadataCompleteness":0.5,"metadataFlags":[],"metadataAvailable":true},
             "review":{"status":"PENDING","suggestedClientId":"${TestData.CLIENT_A}","assignedClientId":null}}
        """.trimIndent()
        jdbc.update(
            "INSERT INTO tenant_common.document_confidence " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, decision, " +
                " classification_confidence, matching_confidence, result) " +
                "VALUES (?, ?, ?, ?, 'w4-facade-ocr', 'REVIEW_REQUIRED', 0.98, 0.70, ?)",
            "cf000000-0000-0000-0000-000000000001", tenant, firm, documentId, result
        )
    }

    private fun auditCount(action: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action)["n"] as Number).toInt()

    private fun filingStatus(documentId: String): String? =
        jdbc.queryForList(
            "SELECT status FROM tenant_common.document_filing WHERE document_id = ? AND tenant_id = ? AND firm_id = ?",
            arrayOf(documentId, tenant, firm), String::class.java
        ).singleOrNull()

    private fun adminAuth() = "Bearer ${token(TestData.USER_ADMIN)}"

    // ── 1. the full staff lifecycle over HTTP ─────────────────────────────

    @Test
    fun `the full staff review lifecycle works over HTTP`() {
        enqueue(TestData.DOC, TestData.CLIENT_A)
        seedConfidence(TestData.DOC)

        // worklist:
        mockMvc.perform(get("/api/v1/staff/review-queue/pending").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].documentId").value(TestData.DOC))
            .andExpect(jsonPath("$[0].status").value("PENDING"))

        // detail carries the confidence snapshot (separate confidences, no blend):
        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.item.status").value("PENDING"))
            .andExpect(jsonPath("$.confidenceRecord.classificationConfidence").value(0.98))
            .andExpect(jsonPath("$.confidenceRecord.clientMatchingConfidence").value(0.70))
            .andExpect(jsonPath("$.confidenceRecord.overallDecision").value("REVIEW_REQUIRED"))

        // claim:
        mockMvc.perform(post("/api/v1/staff/review-queue/${TestData.DOC}/claim").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("IN_REVIEW"))

        // approve (auto-file OFF → PENDING filing intent):
        mockMvc.perform(post("/api/v1/staff/review-queue/${TestData.DOC}/approve").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("APPROVED"))
        assertAuditCount("document_review.approved")
        org.junit.jupiter.api.Assertions.assertEquals("PENDING", filingStatus(TestData.DOC), "the intent is recorded")

        // idempotent re-approval:
        mockMvc.perform(post("/api/v1/staff/review-queue/${TestData.DOC}/approve").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("APPROVED"))
        assertAuditCount("document_review.approved")

        // explicit filing trigger:
        mockMvc.perform(
            post("/api/v1/staff/documents/${TestData.DOC}/file")
                .contentType("application/json").content("""{"method":"STAFF_ASSISTED"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("FILIED"))

        // the filing location is queryable:
        mockMvc.perform(get("/api/v1/staff/documents/${TestData.DOC}/filing-location").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.documentId").value(TestData.DOC))
            .andExpect(jsonPath("$.status").value("FILIED"))

        // a staff metadata correction (versioned, audit-sealed):
        mockMvc.perform(
            post("/api/v1/staff/documents/${TestData.DOC}/corrections")
                .contentType("application/json")
                .content("""{"field":"financialYear","value":"2025/26","reason":"year was misread"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.field").value("financialYear"))
            .andExpect(jsonPath("$.correctedValue").value("2025/26"))
            .andExpect(jsonPath("$.version").value(1))
        assertAuditCount("document_review.metadata_corrected")

        // correction history:
        mockMvc.perform(get("/api/v1/staff/documents/${TestData.DOC}/corrections").header("Authorization", adminAuth()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].correctedBy").value(TestData.USER_ADMIN))
    }

    private fun assertAuditCount(action: String) {
        org.junit.jupiter.api.Assertions.assertEquals(
            1, auditCount(action), "action '$action' must be sealed into the audit chain exactly once"
        )
    }

    // ── 2. state machine over HTTP ────────────────────────────────────────

    @Test
    fun `a granted Staff user can correct approve and file over HTTP`() {
        seedRole(TestData.ROLE_STAFF, "STAFF", """["client_file:read","client_file:write"]""")
        seedUser(TestData.USER_STAFF, TestData.ROLE_STAFF)
        val staffAuth = "Bearer ${token(TestData.USER_STAFF)}"
        enqueue(TestData.DOC, TestData.CLIENT_A)
        val url = "/api/v1/staff/review-queue/${TestData.DOC}"
        mockMvc.perform(post("$url/claim").header("Authorization", staffAuth)).andExpect(status().isNotFound)
        jdbc.update("INSERT INTO tenant_common.client_file_grants (id,tenant_id,firm_id,user_id,client_file_id,permission) VALUES (?,?,?,?,?,'read')",
            java.util.UUID.randomUUID().toString(), tenant, firm, TestData.USER_STAFF, TestData.CLIENT_FILE)
        mockMvc.perform(post("$url/claim").header("Authorization", staffAuth)).andExpect(status().isNotFound)
        jdbc.update("UPDATE tenant_common.client_file_grants SET permission='write' WHERE user_id=?", TestData.USER_STAFF)
        mockMvc.perform(post("/api/v1/staff/documents/${TestData.DOC}/corrections")
            .contentType("application/json").content("""{"field":"financialYear","value":"2025/26"}""")
            .header("Authorization", staffAuth)).andExpect(status().isOk)
        seedConfidence(TestData.DOC)
        mockMvc.perform(post("$url/claim").header("Authorization", staffAuth)).andExpect(status().isOk)
        mockMvc.perform(post("$url/approve").header("Authorization", staffAuth))
            .andExpect(status().isOk).andExpect(jsonPath("$.status").value("APPROVED"))
        mockMvc.perform(post("/api/v1/staff/documents/${TestData.DOC}/file")
            .contentType("application/json").content("""{"method":"STAFF_ASSISTED"}""").header("Authorization", staffAuth))
            .andExpect(status().isOk).andExpect(jsonPath("$.status").value("FILIED"))
    }

    @Test
    fun `an approved decision that is rejected first is a 409 on approve`() {
        enqueue(TestData.DOC, TestData.CLIENT_A)

        mockMvc.perform(
            post("/api/v1/staff/review-queue/${TestData.DOC}/decision")
                .contentType("application/json")
                .content("""{"decision":"REJECTED","notes":"not a valid record"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("REJECTED"))

        // a decision is final — approve must 409, not re-open:
        mockMvc.perform(post("/api/v1/staff/review-queue/${TestData.DOC}/approve").header("Authorization", adminAuth()))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error").value("INVALID_REVIEW_STATE"))
        org.junit.jupiter.api.Assertions.assertNull(filingStatus(TestData.DOC), "a rejected document never enters filing (§3)")
    }

    @Test
    fun `an unknown document detail is a 404, not a 500`() {
        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.OTHER_DOC}").header("Authorization", adminAuth()))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error").value("NOT_FOUND"))
    }

    // ── 3. capability gates surface as 403 ────────────────────────────────

    @Test
    fun `a read-only reviewer can list but cannot decide`() {
        enqueue(TestData.DOC, TestData.CLIENT_A)

        val ro = "Bearer ${token(TestData.USER_READONLY)}"

        mockMvc.perform(get("/api/v1/staff/review-queue/pending").header("Authorization", ro))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].documentId").value(TestData.DOC))

        mockMvc.perform(
            post("/api/v1/staff/review-queue/${TestData.DOC}/decision")
                .contentType("application/json")
                .content("""{"decision":"APPROVED"}""")
                .header("Authorization", ro)
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error").value("UNAUTHORIZED_REVIEWER"))
    }

    @Test
    fun `a read-only reviewer cannot post a metadata correction (403) — D-010 gate`() {
        enqueue(TestData.DOC, TestData.CLIENT_A)

        val ro = "Bearer ${token(TestData.USER_READONLY)}"

        mockMvc.perform(
            post("/api/v1/staff/documents/${TestData.DOC}/corrections")
                .contentType("application/json")
                .content("""{"field":"financialYear","value":"2025/26"}""")
                .header("Authorization", ro)
        )
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error").value("UNAUTHORIZED_REVIEWER"))
        // ...but listing the (empty) correction history is a read and stays open:
        mockMvc.perform(get("/api/v1/staff/documents/${TestData.DOC}/corrections").header("Authorization", ro))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(0))
    }

    // ── 4. authentication failures surface as 401 ────────────────────────

    @Test
    fun `a request without a token is rejected with 401`() {
        enqueue(TestData.DOC, TestData.CLIENT_A)

        mockMvc.perform(get("/api/v1/staff/review-queue/pending"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.error").value("UNAUTHENTICATED"))
    }

    @Test
    fun `a garbage token is rejected with 401`() {
        enqueue(TestData.DOC, TestData.CLIENT_A)

        mockMvc.perform(get("/api/v1/staff/review-queue/pending").header("Authorization", "Bearer not-a-token"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `a token signed with a foreign secret is rejected with 401`() {
        val forged = JWT.create()
            .withIssuer("haawks-identity")
            .withSubject(TestData.USER_ADMIN)
            .withClaim("tid", tenant)
            .withClaim("fid", firm)
            .sign(Algorithm.HMAC256("someone-elses-secret"))

        mockMvc.perform(get("/api/v1/staff/review-queue/pending").header("Authorization", "Bearer $forged"))
            .andExpect(status().isUnauthorized)
    }

    // ── 5. tenant/firm isolation — the token's firm is the scope ─────────

    @Test
    fun `a token of another firm has zero access to this firm's queue`() {
        // USER_ADMIN's roles belong to TestData.FIRM; bound to OTHER_FIRM
        // (the token's fid claim) they are invisible → the capability gate
        // fails closed BEFORE any store read:
        enqueue(TestData.DOC, TestData.CLIENT_A)

        val other = "Bearer ${token(TestData.USER_ADMIN, firmId = TestData.OTHER_FIRM)}"

        mockMvc.perform(get("/api/v1/staff/review-queue/${TestData.DOC}").header("Authorization", other))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error").value("UNAUTHORIZED_REVIEWER"))

        mockMvc.perform(get("/api/v1/staff/review-queue/pending").header("Authorization", other))
            .andExpect(status().isForbidden)
    }

    // ── 6. validation over HTTP ────────────────────────────────────────────

    @Test
    fun `an unknown correction field is rejected with 400`() {
        mockMvc.perform(
            post("/api/v1/staff/documents/${TestData.DOC}/corrections")
                .contentType("application/json")
                .content("""{"field":"bogusField","value":"x"}""")
                .header("Authorization", adminAuth())
        )
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error").value("BAD_REQUEST"))
    }
}
