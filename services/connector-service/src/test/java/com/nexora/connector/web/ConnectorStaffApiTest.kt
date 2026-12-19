package com.nexora.connector.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.nexora.connector.support.ConnectorTestData
import com.nexora.connector.support.ConnectorTestSupport
import com.nexora.connector.support.FakeUploadStorage
import com.nexora.connector.support.ZipBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext

/**
 * The staff REST facade, exercised end-to-end over MockMvc against the
 * ACTUAL graph (real H2, the real service beans, the real
 * [JwtContextFilter]).
 *
 * The filter is exercised for real: every request carries a Bearer token
 * minted with the test `identity.jwt-secret` — the same HMAC secret every
 * service verifies — so a green run proves the tenant/firm binding comes
 * ONLY from the verified token, never from client headers. The spoof test
 * asserts the inverse: a client-controlled `X-Tenant-ID` header is ignored.
 *
 * Boot 4 modularised the test-autoconfigure annotations, so the MockMvc is
 * built straight from the test's [WebApplicationContext] with the filter
 * added explicitly (the same shape as capture-service's
 * [com.nexora.capture.web.ReviewStaffApiTest]).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "server.address=127.0.0.1",
        "spring.profiles.active=test",
        "identity.jwt-secret=test-facade-secret"
    ]
)
class ConnectorStaffApiTest {

    @Autowired private lateinit var webAppContext: WebApplicationContext
    @Autowired private lateinit var jwtFilter: JwtContextFilter
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var storage: FakeUploadStorage

    private val mockMvc: MockMvc by lazy {
        val builder: DefaultMockMvcBuilder = MockMvcBuilders.webAppContextSetup(webAppContext)
        builder.addFilters<DefaultMockMvcBuilder>(jwtFilter)
        builder.build()
    }

    private val tenant = ConnectorTestData.TENANT
    private val firm = ConnectorTestData.FIRM

    private fun token(user: String = ConnectorTestData.USER, tenantId: String = tenant, firmId: String = firm, role: String = "FIRM_ADMIN"): String =
        JWT.create()
            .withIssuer("nexora-identity")
            .withSubject(user)
            .withClaim("tid", tenantId)
            .withClaim("fid", firmId)
            .withClaim("role_name", role)
            .sign(Algorithm.HMAC256("test-facade-secret"))

    /** The facade's auth header — the same shape capture-service's
     *  ReviewStaffApiTest uses (Spring 7's RequestPostProcessor SAM is
     *  single-arg; a plain .header("Authorization", …) is simpler and
     *  proven). */
    private fun bearer(token: String): String = "Bearer $token"

    @BeforeEach
    fun setUp() {
        ConnectorTestSupport.clean(jdbc)
        jdbc.update("MERGE INTO tenant_common.firms (id, tenant_id, verification_status) KEY(id) VALUES (?, ?, 'APPROVED')",
            java.util.UUID.fromString(firm), java.util.UUID.fromString(tenant))
        storage.reset()
        ConnectorTestSupport.seedClientFile(jdbc, tenant, firm, ConnectorTestData.CLIENT_FILE)
        // Recreate the consent tree per test (class-order independent —
        // see ConnectorTestData.prepareSourceBase): each class's tearDown
        // removes the tree, so the next class's setUp must rebuild it.
        val base = ConnectorTestData.prepareSourceBase()
        java.io.File("${base.absolutePath}/invoices").mkdirs()
        java.io.File("${base.absolutePath}/invoices/inv-web.pdf").writeText("web-inv")
    }

    @Test
    fun staffCannotManageConnectors() {
        val base = "/api/v1/staff"
        val id = java.util.UUID.randomUUID()
        for (route in listOf("bulk-imports/missing", "bulk-imports/finish", "bulk-imports/$id/resume",
            "connectors/dropbox/backfill", "connectors/xero/stop-capture")) {
            mockMvc.perform(post("$base/$route").header("Authorization", bearer(token(role = "STAFF")))
                .contentType("application/json").content("{}")).andExpect(status().isForbidden)
        }
        mockMvc.perform(get("$base/bulk-imports/$id").header("Authorization", bearer(token(role = "STAFF"))))
            .andExpect(status().isForbidden)
        mockMvc.perform(get("/api/v1/staff/connectors/status").header("Authorization", bearer(token(role = "STAFF"))))
            .andExpect(status().isForbidden)
    }

    @Test
    fun pendingFirmsCannotCapture() {
        jdbc.update("UPDATE tenant_common.firms SET verification_status = 'PENDING' WHERE id = ?", java.util.UUID.fromString(firm))
        mockMvc.perform(get("/api/v1/staff/connectors").header("Authorization", bearer(token())))
            .andExpect(status().isOk).andExpect(jsonPath("$.captureAllowed").value(false))
        mockMvc.perform(post("/api/v1/staff/bulk-imports/{id}/resume", ConnectorTestData.CLIENT_FILE)
            .header("Authorization", bearer(token()))).andExpect(status().isForbidden)
    }

    @org.springframework.boot.test.web.server.LocalServerPort
    private var port: Int = 0

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HAAWKS_WEB_SMOKE", matches = "true")
    fun webClientRoundTrip() {
        val web = java.io.File("../../clients/web").canonicalFile
        val process = ProcessBuilder("node", "node_modules/vitest/vitest.mjs", "run", "src/lib/api/connector.live.test.ts")
            .directory(web).redirectErrorStream(true)
        process.environment()["TEST_CONNECTOR_PORT"] = port.toString()
        process.environment()["TEST_CONNECTOR_TOKEN"] = token()
        process.environment()["TEST_CLIENT_FILE"] = ConnectorTestData.CLIENT_FILE
        val child = process.start()
        val output = child.inputStream.bufferedReader().readText()
        assertEquals(0, child.waitFor(), output.replace(token(), "[test token]"))
    }

    @AfterEach
    fun tearDown() {
        ConnectorTestData.deleteSourceBase()
        storage.reset()
    }

    // ── connection registry endpoints ────────────────────────────────────

    @Test
    fun `connect + status + disconnect over the facade, all from the verified token`() {
        mockMvc.perform(
            post("/api/v1/staff/connectors/connect")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"local_folder","sourceName":"Client Drive","scope":{"root":"invoices"}}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("CONNECTED"))
            .andExpect(jsonPath("$.connectionId").exists())

        mockMvc.perform(get("/api/v1/staff/connectors/status").header("Authorization", bearer(token())))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$[0].sourceType").value("local_folder"))
            .andExpect(jsonPath("$[0].status").value("CONNECTED"))

        mockMvc.perform(post("/api/v1/staff/connectors/local_folder/disconnect").header("Authorization", bearer(token())))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.disconnected").value(true))
    }

    @org.springframework.beans.factory.annotation.Autowired
    private lateinit var watches: com.nexora.connector.bulk.AutomaticCapture

    @Test
    fun `ongoing capture limits new files to approved and selected folders and stops on request`() {
        val url = "/api/v1/staff/connectors"
        fun send(path: String, body: String = "{}") {
            mockMvc.perform(post(url + path).header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk)
        }
        send("/connect", """{"sourceType":"local_folder","scope":{"root":"invoices"}}""")
        try {
            send("/local_folder/backfill", """{"clientFileId":"${ConnectorTestData.CLIENT_FILE}","folders":["invoices"],"automatic":true}""")
            assertEquals(1, storage.uploaded().size)
            val dir = java.io.File(ConnectorTestData.prepareSourceBase(), "invoices")
            dir.mkdirs()
            java.io.File(dir, "fresh.pdf").writeText("new")
            java.io.File(dir, "private").mkdirs()
            java.io.File(dir, "private/hidden.pdf").writeText("excluded")
            jdbc.update("UPDATE tenant_common.firms SET verification_status='PENDING' WHERE id=?", java.util.UUID.fromString(firm))
            watches.tick()
            assertEquals(1, storage.uploaded().size)
            jdbc.update("UPDATE tenant_common.firms SET verification_status='APPROVED' WHERE id=?", java.util.UUID.fromString(firm))
            watches.tick()
            watches.tick()
            assertEquals(2, storage.uploaded().size)
            send("/local_folder/stop-capture")
            java.io.File(dir, "later.pdf").writeText("after stop")
            watches.tick()
            assertEquals(2, storage.uploaded().size)
        } finally { send("/local_folder/stop-capture") }
    }

    @Test
    fun `backfill the connected source over the facade`() {
        mockMvc.perform(
            post("/api/v1/staff/connectors/connect")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"local_folder","scope":{"root":"invoices"}}""")
        ).andExpect(status().isOk)

        mockMvc.perform(get("/api/v1/staff/connectors/local_folder/sources").header("Authorization", bearer(token())))
            .andExpect(status().isOk).andExpect(jsonPath("$[0].count").value(1))
        assertEquals(0, storage.uploaded().size)
        mockMvc.perform(
            post("/api/v1/staff/connectors/local_folder/backfill")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"clientFileId":"${ConnectorTestData.CLIENT_FILE}"}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.report.status").value("COMPLETED"))
            .andExpect(jsonPath("$.report.captured").value(1))
            .andExpect(jsonPath("$.newDocuments").value(1))
        assertEquals(1, storage.uploaded().size, "the backfilled file reached the object store")
    }

    @Test
    fun `a matching-driven backfill starts without any client file selection`() {
        mockMvc.perform(
            post("/api/v1/staff/connectors/connect")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"local_folder","scope":{"root":"invoices"}}""")
        ).andExpect(status().isOk)

        // No clientFileId — the PRD's default matching-driven lane. The body
        // even omits the key entirely (the DTO field is optional, §4).
        mockMvc.perform(
            post("/api/v1/staff/connectors/local_folder/backfill")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.report.status").value("COMPLETED"))
            .andExpect(jsonPath("$.report.captured").value(1))

        assertEquals(1, storage.uploaded().size)
        assertTrue(storage.uploaded().keys.all { it.contains("$tenant/$firm/inbox/") },
            "an unassigned capture is stored under the firm inbox segment: " + storage.uploaded().keys)
        assertEquals(
            1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.files WHERE client_file_id IS NULL"),
            "the document is captured unassigned — the pipeline's matching resolves it")
        assertEquals(
            0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.files WHERE client_file_id IS NOT NULL"),
            "nothing was filed into a client file by the backfill itself")
    }

    @Test
    fun `an empty folder selection is rejected before a run is created`() {
        mockMvc.perform(
            post("/api/v1/staff/connectors/connect")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"local_folder","scope":{"root":"invoices"}}""")
        ).andExpect(status().isOk)

        mockMvc.perform(
            post("/api/v1/staff/connectors/local_folder/backfill")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"folders":[]}""")
        )
            .andExpect(status().isBadRequest)
        assertEquals(0, storage.uploaded().size)
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"))
    }

    // ── §6.6 / §6.4 provider endpoints over the facade ───────────────────

    /**
     * The two provider-specific backfill endpoints (§6.6 contact-first
     * client-file creation + §6.4 event landing) are thin wrappers over
     * [ProviderBackfillSupport] — the Xero walk itself is covered at that
     * layer ([com.nexora.connector.saas.ProviderBackfillSupportTest]),
     * so here the facade is exercised the way it will actually be
     * called: over MockMvc with the verified JWT, against a
     * [local_folder] connection (no provider, no credential): both
     * operations are clean zeros for a source with no contact list /
     * event stream, never errors.
     */
    @Test
    fun `provision-clients and poll-events over the facade are clean no-ops for a local folder`() {
        // The operations re-read the connection row (the firm's consented
        // scope), so a live connection must exist first.
        mockMvc.perform(
            post("/api/v1/staff/connectors/connect")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"local_folder","scope":{"root":"invoices"}}""")
        ).andExpect(status().isOk)

        mockMvc.perform(
            post("/api/v1/staff/connectors/local_folder/provision-clients")
                .header("Authorization", bearer(token()))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sourceType").value("local_folder"))
            .andExpect(jsonPath("$.clientsCreated").value(0))

        mockMvc.perform(
            post("/api/v1/staff/connectors/local_folder/poll-events")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"since":null}""")
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.sourceType").value("local_folder"))
            .andExpect(jsonPath("$.newEvents").value(0))

        // A source type the registry does not serve is refused at the
        // registry boundary (the module's UNKNOWN_SOURCE surface, the
        // same 404 posture the report/resume endpoints use for a
        // foreign run id) — not with a silent empty result.
        mockMvc.perform(
            post("/api/v1/staff/connectors/no-such-source/provision-clients")
                .header("Authorization", bearer(token()))
        )
            .andExpect(status().isNotFound)
    }

    // ── F5 ZIP import over the facade ────────────────────────────────────

    @Test
    fun `the report and resume endpoints surface the run's live state over the facade`() {
        // A clean import completes inline; the GET report endpoint reads
        // the SAME reconciliation back (one indexed read of the run row).
        val zip = ZipBuilder.build(mapOf("rep-1.pdf" to "report-1".toByteArray(), "rep-2.pdf" to "report-2".toByteArray()))
        val importRes = mockMvc.perform(
            multipart("/api/v1/staff/bulk-imports")
                .file(MockMultipartFile("file", "report.zip", "application/zip", zip))
                .param("clientFileId", ConnectorTestData.CLIENT_FILE)
                .header("Authorization", bearer(token()))
        )
            .andExpect(status().isOk)
            .andReturn()
        val runId = com.jayway.jsonpath.JsonPath.parse(importRes.getResponse().getContentAsString())
            .read("$.importId") as String

        // The GET report endpoint returns the BARE reconciliation map (its
        // own top-level keys), unlike the wrapped POST-action responses.
        mockMvc.perform(get("/api/v1/staff/bulk-imports/$runId").header("Authorization", bearer(token())))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.importId").value(runId))
            .andExpect(jsonPath("$.status").value("COMPLETED"))
            .andExpect(jsonPath("$.captured").value(2))
            .andExpect(jsonPath("$.pending").value(0))

        // Resume on a terminal run is a clean no-op: nothing is re-driven,
        // nothing new is captured (the durable queue is the recovery path
        // for PENDING/FAILED work, not a re-run of finished items).
        mockMvc.perform(post("/api/v1/staff/bulk-imports/$runId/resume").header("Authorization", bearer(token())))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.report.status").value("COMPLETED"))
            .andExpect(jsonPath("$.newDocuments").value(0))

        // An unknown run id is refused up front, not a silent empty report.
        mockMvc.perform(get("/api/v1/staff/bulk-imports/${ConnectorTestData.u(ConnectorTestData.OTHER_FIRM)}").header("Authorization", bearer(token())))
            .andExpect(status().isBadRequest)
        mockMvc.perform(post("/api/v1/staff/bulk-imports/${ConnectorTestData.u(ConnectorTestData.OTHER_FIRM)}/resume").header("Authorization", bearer(token())))
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `resume leaves a retryable failed item to the drain lane, and the report shows the pending state`() {
        // The first upload attempt fails retryably → the run stays RUNNING
        // (re-drivable items block completion, §6.6 "nothing fails
        // silently"). The inline resume lane deliberately does NOT steal
        // the drain lane's retryable work (re-claiming it would burn the
        // attempt cap with no backoff interval), so a resume reports the
        // same RUNNING state back.
        storage.failNextUploads(1)
        val zip = ZipBuilder.build(mapOf("resilient.pdf" to "resume-survivor".toByteArray()))
        val importRes = mockMvc.perform(
            multipart("/api/v1/staff/bulk-imports")
                .file(MockMultipartFile("file", "flaky.zip", "application/zip", zip))
                .param("clientFileId", ConnectorTestData.CLIENT_FILE)
                .header("Authorization", bearer(token()))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.report.status").value("RUNNING"))
            .andExpect(jsonPath("$.report.failed").value(1))
            .andReturn()
        val runId = com.jayway.jsonpath.JsonPath.parse(importRes.getResponse().getContentAsString())
            .read("$.importId") as String

        mockMvc.perform(post("/api/v1/staff/bulk-imports/$runId/resume").header("Authorization", bearer(token())))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.report.status").value("RUNNING"))
            .andExpect(jsonPath("$.report.failed").value(1))

        // The GET report endpoint surfaces the same pending state (the
        // bare reconciliation shape: top-level `status` / `failed`).
        mockMvc.perform(get("/api/v1/staff/bulk-imports/$runId").header("Authorization", bearer(token())))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.importId").value(runId))
            .andExpect(jsonPath("$.status").value("RUNNING"))
            .andExpect(jsonPath("$.failed").value(1))
            .andExpect(jsonPath("$.pending").value(0))
    }

    @Test
    fun `a multipart ZIP import drives to a reconciliation report`() {
        val zip = ZipBuilder.build(mapOf("f1.pdf" to "facade-1".toByteArray(), "f2.pdf" to "facade-2".toByteArray()))
        mockMvc.perform(
            multipart("/api/v1/staff/bulk-imports")
                .file(MockMultipartFile("file", "drive.zip", "application/zip", zip))
                .param("clientFileId", ConnectorTestData.CLIENT_FILE)
                .header("Authorization", bearer(token()))
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.report.status").value("COMPLETED"))
            .andExpect(jsonPath("$.report.captured").value(2))
            .andExpect(jsonPath("$.newDocuments").value(2))
    }

    // ── security posture: the tenant comes ONLY from the verified token ──

    @Test
    fun `a request without a valid token is rejected with 401`() {
        mockMvc.perform(get("/api/v1/staff/connectors/status"))
            .andExpect(status().isUnauthorized)
        mockMvc.perform(get("/api/v1/staff/connectors/status").header("Authorization", bearer("garbage")))
            .andExpect(status().isUnauthorized)
        // A token signed with a FOREIGN secret must not verify (fail-closed).
        val foreign = JWT.create().withIssuer("nexora-identity").withClaim("tid", tenant).withClaim("fid", firm)
            .sign(Algorithm.HMAC256("some-other-secret"))
        mockMvc.perform(get("/api/v1/staff/connectors/status").header("Authorization", bearer(foreign)))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun `a client-supplied X-Tenant-ID header is never trusted`() {
        // Seed a connection for the TOKEN's firm. A request that ALSO sends
        // spoof tenant/firm headers must act as the token's firm — the
        // headers are never read (the tenant-spoofing vector core-app
        // explicitly blocks), so no row is ever written for the spoofed firm.
        mockMvc.perform(
            post("/api/v1/staff/connectors/connect")
                .header("Authorization", bearer(token()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"sourceType":"local_folder","scope":{"root":"invoices"}}""")
                .header("X-Tenant-ID", ConnectorTestData.OTHER_TENANT)
                .header("X-Firm-ID", ConnectorTestData.OTHER_FIRM)
        ).andExpect(status().isOk)

        assertEquals(
            1,
            ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM public.connector_connections WHERE firm_id = ?", java.util.UUID.fromString(firm)),
            "the registry row belongs to the token's firm"
        )
        assertEquals(
            0,
            ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM public.connector_connections WHERE firm_id = ?", java.util.UUID.fromString(ConnectorTestData.OTHER_FIRM)),
            "no registry row was created for the spoofed firm"
        )
    }
}
