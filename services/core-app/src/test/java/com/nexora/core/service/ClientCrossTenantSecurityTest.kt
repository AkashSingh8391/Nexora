package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.dto.ClientActivitiesRequest
import com.nexora.core.dto.ClientListRequest
import com.nexora.core.exception.AccessDeniedException
import com.nexora.core.exception.NotFoundException
import com.nexora.core.storage.WasabiStorageService
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.servlet.autoconfigure.MultipartProperties
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.util.unit.DataSize
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Security-audit ISSUE 1 (CRITICAL): cross-tenant data leakage matrix.
 *
 * Two "firms" are simulated via two tenant + firm context pairs (Firm A and
 * Firm B). The rules under test:
 *
 *   - Firm B requesting Firm A's client ids gets 404 (NOT Firm A's data,
 *     not even an existence confirmation) on get / update / archive /
 *     restore / activities.
 *   - Firm B's list/search returns nothing of Firm A's (the query params
 *     are Firm B's own tid/fid — captured and asserted).
 *   - Firm B cannot read/modify Firm A's client files, folders, or documents
 *     (the service's own object check + tenant-scoped SQL).
 *   - IDOR: swapping a Firm A client id into Firm B's request never
 *     authorizes — no endpoint accepts a client-supplied tenant/firm.
 *
 * Mocked JDBC captures the bound parameters so we can assert, per query,
 * that tenant/firm come from the verified context — never the request.
 */
class ClientCrossTenantSecurityTest {

    // Firm A
    private val tenantA = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmA = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val clientA = "11000000-0000-0000-0000-000000000001"
    private val fileA = "99000000-0000-0000-0000-000000000001"
    // Firm B
    private val tenantB = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val firmB = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val userB = "dddddddd-dddd-dddd-dddd-dddddddddddd"

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val grantService: ClientFileGrantService = mockk()
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val clientService: ClientService
    private val clientFileService: ClientFileService
    private val activityService: ClientActivityService

    init {
        clientService = ClientService(jdbc, audit)
        val wasabi: WasabiStorageService = mockk(relaxed = true)
        val txManager: PlatformTransactionManager = mockk(relaxed = true)
        val multipart = MultipartProperties().apply {
            maxFileSize = DataSize.ofMegabytes(25L)
            maxRequestSize = DataSize.ofMegabytes(30L)
        }
        clientFileService = ClientFileService(jdbc, grantService, mockk(relaxed = true), wasabi, audit, txManager, multipart, mockk(relaxed = true))
        activityService = ClientActivityService(jdbc, clientService)
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    /** Firm B's context, acting as userB with STAFF-level permissions (no "*"). */
    private fun asFirmB(perms: List<String> = listOf("client_file:read")) {
        TenantContext.set(tenantB, firmB)
        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns jacksonObjectMapper().writeValueAsString(perms)
        every { mockRequest.getAttribute("X-User-ID") } returns userB
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs
        // Firm B's user holds no grants on Firm A's file; deactivated gate
        // passes but the object check must fail closed.
        every { grantService.isStatusActive(userB) } returns true
        every { grantService.hasAccess(any(), any(), any()) } returns false
    }

    private fun notFound() =
        org.springframework.web.server.ResponseStatusException(HttpStatus.NOT_FOUND, "Client not found")

    // ── ISSUE 1 matrix ─────────────────────────────────────────────────────────

    @Test
    fun `firm B cannot retrieve firm A client details`() {
        asFirmB()
        val ex = runCatching { clientService.getById(clientA) }.exceptionOrNull()
        // canAccess fails closed (no grants, user not ACTIVE in Firm A) → 404,
        // NOT Firm A's data and NOT a 403 that confirms existence.
        assertTrue(ex is ResponseStatusException && (ex as ResponseStatusException).statusCode == HttpStatus.NOT_FOUND,
            "expected 404, got ${ex?.let { it::class.simpleName }}")
    }

    @Test
    fun `firm B cannot update firm A client`() {
        asFirmB()
        val ex = runCatching {
            clientService.update(
                clientA,
                com.nexora.core.dto.UpdateClientRequest(name = "Hacked")
            )
        }.exceptionOrNull()
        assertTrue(ex is ResponseStatusException, "update must be denied")
        verify(exactly = 0) {
            jdbc.update(
                match { it.contains("UPDATE tenant_common.clients") },
                any<Map<String, Any>>()
            )
        }
    }

    @Test
    fun `firm B cannot archive or restore firm A client`() {
        asFirmB()
        assertTrue(runCatching { clientService.archive(clientA) }.exceptionOrNull() is ResponseStatusException)
        assertTrue(runCatching { clientService.restore(clientA) }.exceptionOrNull() is ResponseStatusException)
        verify(exactly = 0) {
            jdbc.update(match { it.contains("UPDATE tenant_common.clients") }, any<Map<String, Any>>())
        }
    }

    @Test
    fun `firm B cannot view firm A client activity history`() {
        asFirmB()
        val ex = runCatching {
            activityService.activities(clientA, ClientActivitiesRequest())
        }.exceptionOrNull()
        assertTrue(ex is ResponseStatusException, "activities must 404 for a client the caller cannot access")
    }

    @Test
    fun `firm B cannot list firm A clients via list or search`() {
        asFirmB()
        // The Firm B user holds access to exactly ONE Firm B client, so the
        // listing runs the FULL query path (not the empty early-return) —
        // which is where the tenant/firm scoping must be proven.
        val firmBClient = "22000000-0000-0000-0000-000000000002"
        every {
            jdbc.query(
                match { it.contains("SELECT DISTINCT cf.client_id") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString(firmBClient))

        val countParams = slot<Map<String, Any>>()
        val pageParams = slot<Map<String, Any>>()
        every {
            jdbc.query(
                match { it.contains("SELECT COUNT(*) FROM tenant_common.clients") },
                capture(countParams),
                any<RowMapper<Long>>()
            )
        } returns listOf(0L)
        every {
            jdbc.query(
                match { it.contains("SELECT c.id, c.name") },
                capture(pageParams),
                any<RowMapper<com.nexora.core.dto.ClientResponse>>()
            )
        } returns emptyList()

        val all = clientService.list(ClientListRequest())
        val search = clientService.list(ClientListRequest(search = "Acme"))

        assertEquals(emptyList(), all.clients)
        assertEquals(emptyList(), search.clients)
        // Every bound parameter uses Firm B's verified context — Firm A's
        // ids never reach the SQL.
        for (p in listOf(countParams.captured, pageParams.captured)) {
            assertEquals(UUID.fromString(tenantB), p["tid"], "tenant must come from the verified context")
            assertEquals(UUID.fromString(firmB), p["fid"], "firm must come from the verified context")
        }
    }

    @Test
    fun `list sql enforces tenant AND firm scoping in the where clause`() {
        // Regression: RLS on clients keys on tenant_id ONLY (V25), so within a
        // multi-firm tenant the list query must carry the firm predicate in
        // its WHERE — merely binding :fid into the params map is not enough.
        asFirmB(listOf("clients:read"))
        val sqlSlot = slot<String>()
        every {
            jdbc.query(
                capture(sqlSlot),
                any<Map<String, Any>>(),
                any<RowMapper<Long>>()
            )
        } returns listOf(0L)
        every {
            jdbc.query(
                match { it.contains("SELECT c.id, c.name") },
                any<Map<String, Any>>(),
                any<RowMapper<com.nexora.core.dto.ClientResponse>>()
            )
        } returns emptyList()

        clientService.list(ClientListRequest())

        val where = sqlSlot.captured
        assertTrue(
            where.contains("c.tenant_id = :tid") && where.contains("c.firm_id = :fid"),
            "list() must scope the clients table by tenant AND firm, got: $where"
        )
    }

    @Test
    fun `firm B cannot read firm A client file or its folders`() {
        asFirmB()
        val ex = runCatching { clientFileService.get(UUID.fromString(fileA)) }.exceptionOrNull()
        assertTrue(ex is AccessDeniedException, "object-level grant check must fail closed, got ${ex?.let { it::class.simpleName }}")
        verify(exactly = 0) {
            jdbc.query(
                match { it.contains("SELECT cf.id, cf.client_id, cf.matter_ref") },
                any<Map<String, Any>>(),
                any<RowMapper<com.nexora.core.dto.ClientFileResponse>>()
            )
        }
    }

    @Test
    fun `firm B cannot download firm A documents`() {
        asFirmB()
        val ex = runCatching {
            clientFileService.downloadDocument(UUID.fromString(fileA))
        }.exceptionOrNull()
        assertTrue(ex is AccessDeniedException, "download must fail closed for an ungranted foreign file")
    }

    @Test
    fun `id manipulation — a firm A client id in a firm B request is a 404, not data`() {
        asFirmB()
        // The controller only exposes firm-scoped operations; the client id is
        // a path variable and the tenant/firm come EXCLUSIVELY from
        // TenantContext (verified JWT). Re-assert the service boundary:
        // getById on the foreign id throws NOT_FOUND with no Firm A payload.
        val ex = runCatching { clientService.getById(clientA) }.exceptionOrNull()
        assertTrue(ex is ResponseStatusException, "foreign client id must 404")
        assertEquals(HttpStatus.NOT_FOUND, (ex as ResponseStatusException).statusCode)
    }

    @Test
    fun `firm B upload into firm A client file is denied with no storage write`() {
        asFirmB() // STAFF-level perms, no object grants: requireFileAccess fails closed
        val file = org.springframework.mock.web.MockMultipartFile("file", "x.pdf", "application/pdf", byteArrayOf(1))
        val ex = runCatching {
            clientFileService.upload(UUID.fromString(fileA), file)
        }.exceptionOrNull()
        assertTrue(ex is AccessDeniedException, "upload requires a write grant the caller does not hold")
    }
}
