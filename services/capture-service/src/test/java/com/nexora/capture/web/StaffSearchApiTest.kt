package com.nexora.capture.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.nexora.capture.support.TestData
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import java.util.UUID

/**
 * Sprint 6 (F3): the staff document-search + capture-log feed over MockMvc
 * against the ACTUAL service graph (real H2, real [com.nexora.capture.search
 * .DocumentSearchService] / [com.nexora.capture.search.DocumentSearchStore]
 * beans, real [JwtContextFilter] + [com.nexora.capture.review.ReviewAuthorization]).
 *
 * Covers the two-tier authorisation (§9 / §405–407) + the PRD §7.3
 * "results permission-filtered" semantics:
 *  - a FIRM_ADMIN (`*`) searches the WHOLE firm (object-tier bypass);
 *  - a STAFF member with a read grant on ONE client file sees ONLY that
 *    file's documents (object-tier filter, not denial);
 *  - a user with no client-file read capability → 403 (role tier);
 *  - no / invalid Bearer token → 401 (the tenant/firm come ONLY from the
 *    verified token, never headers).
 * And the search filters (name fragment, client, type, source, date range).
 */
@SpringBootTest(
    properties = [
        "spring.profiles.active=test",
        "identity.jwt-secret=test-facade-secret"
    ]
)
class StaffSearchApiTest {

    @Autowired private lateinit var webAppContext: WebApplicationContext
    @Autowired private lateinit var jwtFilter: JwtContextFilter
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val mockMvc: MockMvc by lazy {
        val builder: DefaultMockMvcBuilder = MockMvcBuilders.webAppContextSetup(webAppContext)
        builder.addFilters<DefaultMockMvcBuilder>(jwtFilter)
        builder.build()
    }

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    /** A second dedicated client file (client B) the staff user has no grant on. */
    private val clientFileB = "67777777-7777-7777-7777-777777777777"

    /** A full `Authorization: Bearer …` header value (the filter requires the `Bearer ` scheme). */
    private fun token(user: String, firmId: String = firm, role: String = "FIRM_ADMIN"): String =
        "Bearer " + JWT.create()
            .withIssuer("nexora-identity")
            .withSubject(user)
            .withClaim("tid", tenant)
            .withClaim("fid", firmId)
            .withClaim("role_name", role)
            .sign(Algorithm.HMAC256("test-facade-secret"))

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_captures")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.client_file_grants")
        jdbc.update("DELETE FROM tenant_common.work_group_members")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")

        // team members + the capability vocabulary (V23/V30 role catalog)
        seedRole(TestData.ROLE_ADMIN, "FIRM_ADMIN", """["*"]""")
        seedUser(TestData.USER_ADMIN, TestData.ROLE_ADMIN)
        seedRole(TestData.ROLE_STAFF, "STAFF", """["client_file:read","client_file:preview","client_file:download","client_file:write"]""")
        seedUser(TestData.USER_STAFF, TestData.ROLE_STAFF)
        seedRole("94555555-5555-5555-5555-555555555555", "NO_FILE_CAPS", """["task:read","task:write"]""")
        seedUser("93777777-7777-7777-7777-777777777777", "94555555-5555-5555-5555-555555555555")

        // the client-file tree + two clients
        seedClient(TestData.CLIENT_A, "ABC Limited", fileId = TestData.CLIENT_FILE)
        seedClient(TestData.CLIENT_B, "Beta Co", fileId = clientFileB)

        // documents: two in client file A, one in client file B
        seedDocument(TestData.DOC, TestData.CLIENT_FILE, "q2-report.pdf")
        seedDocument(TestData.DOC3, TestData.CLIENT_FILE, "bank-statement-2026.pdf")
        seedDocument(TestData.OTHER_DOC, clientFileB, "invoice-812.pdf")

        // a classification on one doc (the type / category filter source)
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, document_type, category, classification_status, matching_status, result) " +
                "VALUES (?, ?, ?, ?, ?, ?, 'CLASSIFIED', 'MATCHED', '{}')",
            UUID.randomUUID().toString(), tenant, firm, TestData.DOC, "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS"
        )

        // capture registry rows (the "source" filter + the capture-log feed)
        seedCapture(TestData.DOC, TestData.CLIENT_FILE, "connector_import", "M365 OneDrive")
        seedCapture(TestData.DOC3, TestData.CLIENT_FILE, "client_file_upload", "Manual upload")
        seedCapture(TestData.OTHER_DOC, clientFileB, "connector_import", "Xero")

        // the STAFF user's object-tier read grant: ONLY client file A
        seedReadGrant(TestData.USER_STAFF, TestData.CLIENT_FILE)
    }

    private fun seedRole(roleId: String, name: String, permissions: String) {
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            roleId, firm, name, permissions, true
        )
    }

    private fun seedUser(userId: String, roleId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            userId, tenant, firm, "$userId@t.test", "ACTIVE"
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            userId, roleId
        )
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
                fileId, tenant, firm, clientId, "Default File - $name"
            )
        }
    }

    private fun seedDocument(documentId: String, clientFileId: String, originalName: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, client_file_id, storage_key, original_name, filename, mime_type, size_bytes) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, 'application/pdf', ?)",
            documentId, tenant, firm, clientFileId,
            "$tenant/$firm/${documentId}-$originalName", originalName, originalName, 1024L
        )
    }

    private fun seedCapture(documentId: String, clientFileId: String, source: String, name: String) {
        jdbc.update(
            "INSERT INTO tenant_common.document_captures " +
                "(id, tenant_id, firm_id, document_id, client_file_id, version, original_name, " +
                " storage_key, storage_backend, upload_source, status, captured_at, registered_at) " +
                "VALUES (?, ?, ?, ?, ?, 1, ?, ?, 'wasabi', ?, 'CAPTURED', NOW(), NOW())",
            UUID.randomUUID().toString(), tenant, firm, documentId, clientFileId,
            name, "$tenant/$firm/$documentId", source
        )
    }

    private fun seedReadGrant(userId: String, fileId: String, permission: String = "read") {
        jdbc.update(
            "INSERT INTO tenant_common.client_file_grants " +
                "(id, tenant_id, firm_id, user_id, client_file_id, permission, revoked_at, expires_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, NULL, NULL)",
            UUID.randomUUID().toString(), tenant, firm, userId, fileId, permission
        )
    }

    private fun docIdsIn(list: List<Map<String, Any?>>) = list.map { it["documentId"] as String }

    private val om = com.fasterxml.jackson.databind.ObjectMapper()
    private val hitsRef = object : com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Any?>>>() {}
    private fun parseList(contentAsString: String): List<Map<String, Any?>> =
        om.readValue(contentAsString, hitsRef)

    // ── 1. FIRM_ADMIN: the object-tier bypass sees the whole firm ─────────

    @Test
    fun `a firm admin searches the whole firm`() {
        mockMvc.perform(get("/api/v1/staff/documents/search").header("Authorization", token(TestData.USER_ADMIN)))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[*].documentId").value(org.hamcrest.Matchers.hasItems(TestData.DOC, TestData.DOC3, TestData.OTHER_DOC)))
    }

    // ── 2. STAFF object-tier: filtered to their granted client file ───────

    @Test
    fun `a staff member sees only their granted client file's documents`() {
        val res = mockMvc.perform(get("/api/v1/staff/documents/search").header("Authorization", token(TestData.USER_STAFF, role = "STAFF")))
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
        val ids = docIdsIn(parseList(res))
        org.junit.jupiter.api.Assertions.assertTrue(ids.contains(TestData.DOC), "granted doc visible")
        org.junit.jupiter.api.Assertions.assertTrue(ids.contains(TestData.DOC3), "granted doc visible")
        org.junit.jupiter.api.Assertions.assertFalse(ids.contains(TestData.OTHER_DOC), "ungranted doc must be filtered out")
    }

    // ── 3. role tier: no client-file read capability → 403 ────────────────

    @Test
    fun `a user with no client-file read capability is denied`() {
        mockMvc.perform(get("/api/v1/staff/documents/search").header("Authorization", token("93777777-7777-7777-7777-777777777777")))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error").value("UNAUTHORIZED_REVIEWER"))
    }

    // ── 4. unauthenticated: no verified JWT context → 401 ────────────────

    @Test
    fun `an unauthenticated search is rejected with 401`() {
        mockMvc.perform(get("/api/v1/staff/documents/search"))
            .andExpect(status().isUnauthorized)
            .andExpect(jsonPath("$.error").value("UNAUTHENTICATED"))
    }

    // ── 5. search filters ─────────────────────────────────────────────────

    @Test
    fun `a name-fragment query filters results case-insensitively`() {
        val res = mockMvc.perform(
            get("/api/v1/staff/documents/search").param("q", "STATEMENT").header("Authorization", token(TestData.USER_ADMIN))
        )
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
        val ids = docIdsIn(parseList(res))
        org.junit.jupiter.api.Assertions.assertEquals(listOf(TestData.DOC3), ids, "only the matching document")
    }

    @Test
    fun `the document-type filter matches the classification`() {
        mockMvc.perform(
            get("/api/v1/staff/documents/search").param("type", "BANK_STATEMENT").header("Authorization", token(TestData.USER_ADMIN))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].documentId").value(TestData.DOC))
            .andExpect(jsonPath("$[0].category").value("SOURCE_FINANCIAL_RECORDS"))
    }

    @Test
    fun `the source filter matches the capture channel`() {
        // Both DOC and OTHER_DOC came in via "connector_import".
        val res = mockMvc.perform(
            get("/api/v1/staff/documents/search").param("source", "client_file_upload").header("Authorization", token(TestData.USER_ADMIN))
        )
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
        val ids = docIdsIn(parseList(res))
        org.junit.jupiter.api.Assertions.assertEquals(listOf(TestData.DOC3), ids, "only the manual-upload document")
    }

    @Test
    fun `the client filter narrows to a client's files`() {
        mockMvc.perform(
            get("/api/v1/staff/documents/search").param("clientId", TestData.CLIENT_B).header("Authorization", token(TestData.USER_ADMIN))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].documentId").value(TestData.OTHER_DOC))
            .andExpect(jsonPath("$[0].clientName").value("Beta Co"))
    }

    // ── 6. the capture-log feed: ordered + permission-filtered ────────────

    @Test
    fun `the capture log lists recent captures newest first for an admin`() {
        mockMvc.perform(
            get("/api/v1/staff/documents/capture-log").param("limit", "10").header("Authorization", token(TestData.USER_ADMIN))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(3))
            .andExpect(jsonPath("$[*].source").value(org.hamcrest.Matchers.hasItems("connector_import", "client_file_upload")))
    }

    @Test
    fun `the capture log is permission-filtered for a staff member`() {
        val res = mockMvc.perform(
            get("/api/v1/staff/documents/capture-log").param("limit", "10").header("Authorization", token(TestData.USER_STAFF, role = "STAFF"))
        )
            .andExpect(status().isOk)
            .andReturn().response.contentAsString
        val docs = parseList(res).map { it["documentId"] as String }
        org.junit.jupiter.api.Assertions.assertTrue(docs.containsAll(listOf(TestData.DOC, TestData.DOC3)))
        org.junit.jupiter.api.Assertions.assertFalse(docs.contains(TestData.OTHER_DOC), "an ungranted capture must be filtered out")
    }

    @Test
    fun `the capture log for an unauthenticated caller is 401`() {
        mockMvc.perform(get("/api/v1/staff/documents/capture-log"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `queue totals and direct reads follow live grants including inherited access`() {
        val user = TestData.USER_STAFF
        val header = token(user, role = "STAFF")
        val url = "/api/v1/staff/review-queue"
        for (doc in listOf(TestData.DOC, TestData.OTHER_DOC)) {
            jdbc.update("INSERT INTO tenant_common.document_review_queue (id,tenant_id,firm_id,document_id) VALUES (?,?,?,?)",
                UUID.randomUUID().toString(), tenant, firm, doc)
        }
        fun count(n: Int) {
            mockMvc.perform(get(url).header("Authorization", header))
                .andExpect(status().isOk).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.total").value(n))
            mockMvc.perform(get("$url/pending").header("Authorization", header))
                .andExpect(status().isOk).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.length()").value(n))
        }
        count(1)
        mockMvc.perform(get("$url/${TestData.OTHER_DOC}").header("Authorization", header)).andExpect(status().isNotFound)
        jdbc.update("INSERT INTO tenant_common.work_group_members (id,tenant_id,firm_id,work_group_id,user_id,client_file_id) VALUES (?,?,?,?,?,?)",
            UUID.randomUUID().toString(), tenant, firm, UUID.randomUUID().toString(), user, TestData.CLIENT_FILE)
        jdbc.update("UPDATE tenant_common.client_file_grants SET revoked_at=NOW() WHERE user_id=?", user)
        count(1)
        jdbc.update("DELETE FROM tenant_common.work_group_members WHERE user_id=?", user)
        count(0)
        mockMvc.perform(get("$url/${TestData.DOC}").header("Authorization", header)).andExpect(status().isNotFound)
    }
}
