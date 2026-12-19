package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.dto.ChangeClientStatusRequest
import com.nexora.core.dto.ClientListRequest
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.web.context.request.RequestContextHolder
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Phase 4: client status / archive / restore lifecycle tests.
 *
 * Coverage (per the Phase 4 spec):
 *  - Active -> Inactive, Inactive -> Active
 *  - Active -> Archived, Archived -> Restored (to remembered status)
 *  - Invalid status rejected
 *  - Unauthorized archive (RBAC: only FIRM_ADMIN's "*" grants clients:manage)
 *  - Cross-tenant archive (404 — the row does not exist in this tenant/firm)
 *  - Archived clients hidden from normal listings
 */
class ClientLifecycleServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val rbac = RBACService()
    private val service = ClientService(jdbc, audit)

    private val clientId = "550e8400-e29b-41d4-a716-446655440000"
    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun withContext() {
        TenantContext.set(tenantId, firmId)
    }

    private fun mockRequestContext(perms: List<String> = listOf("*")) {
        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns jacksonObjectMapper().writeValueAsString(perms)
        every { mockRequest.getAttribute("X-User-ID") } returns tenantId
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs
    }

    /** Stub the lifecycle-row SELECT (the only query containing previous_status). */
    private fun stubLifecycleRow(status: String = "ACTIVE", previousStatus: String = "", name: String = "Acme Ltd") {
        val row: Map<String, Any> = mapOf(
            "name" to name,
            "status" to status,
            "previous_status" to previousStatus,
            "updated_at" to java.time.Instant.now().toString(),
            "created_at" to java.time.Instant.now().toString()
        )
        every {
            jdbc.query(
                match { it.contains("previous_status") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any>>>()
            )
        } returns listOf(row)
    }

    private fun allowStatusUpdate() {
        every { jdbc.update(any<String>(), any<Map<String, Any>>()) } returns 1
    }

    // ── Status transitions ──────────────────────────────────────────────────

    @Test
    fun `active client can be set INACTIVE`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ACTIVE")
        val updates = mutableListOf<String>()
        every { jdbc.update(capture(updates), any<Map<String, Any>>()) } returns 1

        val result = service.changeStatus(clientId, ChangeClientStatusRequest(status = "INACTIVE"))

        assertEquals("INACTIVE", result.status)
        assertFalse(result.archived)
        val statusUpdate = updates.single()
        assertTrue(statusUpdate.contains("UPDATE tenant_common.clients"))
        assertFalse(statusUpdate.contains("client_files"))
        assertFalse(statusUpdate.contains("work_groups"))
        assertFalse(statusUpdate.contains("DELETE"))
        verify {
            audit.record(
                eq(AuditRecorder.Actions.CLIENT_STATUS_CHANGED),
                eq("client"),
                any(),
                eq(tenantId),
                eq("USER"),
                eq(clientId)
            )
        }
    }

    @Test
    fun `already inactive client remains inactive without another database update`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "INACTIVE")

        val result = service.changeStatus(clientId, ChangeClientStatusRequest(status = "INACTIVE"))

        assertEquals("INACTIVE", result.status)
        verify(exactly = 0) { jdbc.update(any<String>(), any<Map<String, Any>>()) }
    }

    @Test
    fun `inactive client can be set ACTIVE`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "INACTIVE")
        allowStatusUpdate()

        val result = service.changeStatus(clientId, ChangeClientStatusRequest(status = "ACTIVE"))

        assertEquals("ACTIVE", result.status)
    }

    @Test
    fun `archived client cannot be set to a status directly`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ARCHIVED", previousStatus = "INACTIVE")

        val ex = runCatching { service.changeStatus(clientId, ChangeClientStatusRequest(status = "INACTIVE")) }.exceptionOrNull()
        assertTrue(ex is com.nexora.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("restore"))
    }

    @Test
    fun `setting ARCHIVED via the status endpoint is rejected`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ACTIVE")

        val ex = runCatching { service.changeStatus(clientId, ChangeClientStatusRequest(status = "ARCHIVED")) }.exceptionOrNull()
        assertTrue(ex is com.nexora.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("/archive"))
    }

    @Test
    fun `setting an invalid status is rejected`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ACTIVE")

        val ex = runCatching { service.changeStatus(clientId, ChangeClientStatusRequest(status = "BOGUS")) }.exceptionOrNull()
        assertTrue(ex is com.nexora.core.exception.ConflictException || ex is IllegalArgumentException)
    }

    // ── Archive / restore ───────────────────────────────────────────────────

    @Test
    fun `active client can be archived`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ACTIVE")
        allowStatusUpdate()

        val result = service.archive(clientId)

        assertEquals("ARCHIVED", result.status)
        assertTrue(result.archived)
        verify {
            audit.record(
                eq(AuditRecorder.Actions.CLIENT_ARCHIVED),
                eq("client"),
                any(),
                eq(tenantId),
                eq("USER"),
                eq(clientId)
            )
        }
    }

    @Test
    fun `inactive client can be archived`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "INACTIVE")
        allowStatusUpdate()

        val result = service.archive(clientId)

        assertEquals("ARCHIVED", result.status)
    }

    @Test
    fun `archiving is idempotent-safe - archiving an archived client conflicts`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ARCHIVED")

        val ex = runCatching { service.archive(clientId) }.exceptionOrNull()
        assertTrue(ex is com.nexora.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("already archived"))
    }

    @Test
    fun `archiving never deletes the client row`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ACTIVE")
        val updateSql = mutableListOf<String>()
        every { jdbc.update(capture(updateSql), any<Map<String, Any>>()) } returns 1

        service.archive(clientId)

        val archiveUpdate = updateSql.single { it.contains("status = 'ARCHIVED'") }
        // The SET clause must change status/metadata only — never delete or
        // touch retention (client files stay exactly where they are).
        val setClause = archiveUpdate.substring(
            archiveUpdate.indexOf("SET"),
            archiveUpdate.indexOf("WHERE")
        )
        assertTrue(setClause.contains("status = 'ARCHIVED'"))
        assertFalse(setClause.contains("deleted_at"), "archive must not touch deleted_at")
        // Pre-archive status is remembered for /restore.
        assertTrue(setClause.contains("previous_status"))
    }

    @Test
    fun `archived client restores to remembered status`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ARCHIVED", previousStatus = "INACTIVE")
        allowStatusUpdate()

        val result = service.restore(clientId)

        assertEquals("INACTIVE", result.status)
        assertFalse(result.archived)
    }

    @Test
    fun `restore without remembered status defaults to ACTIVE`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ARCHIVED", previousStatus = "")
        allowStatusUpdate()

        val result = service.restore(clientId)

        assertEquals("ACTIVE", result.status)
    }

    @Test
    fun `restore honours an explicit target status`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ARCHIVED", previousStatus = "ACTIVE")
        allowStatusUpdate()

        val result = service.restore(clientId, targetStatus = "INACTIVE")

        assertEquals("INACTIVE", result.status)
    }

    @Test
    fun `restoring a non-archived client conflicts`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ACTIVE")

        val ex = runCatching { service.restore(clientId) }.exceptionOrNull()
        assertTrue(ex is com.nexora.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("not archived"))
    }

    @Test
    fun `restore records audit event`() {
        withContext()
        mockRequestContext()
        stubLifecycleRow(status = "ARCHIVED", previousStatus = "ACTIVE")
        allowStatusUpdate()

        service.restore(clientId)

        verify {
            audit.record(
                eq(AuditRecorder.Actions.CLIENT_RESTORED),
                eq("client"),
                any(),
                eq(tenantId),
                eq("USER"),
                eq(clientId)
            )
        }
    }

    // ── Unauthorized / cross-tenant ────────────────────────────────────────

    @Test
    fun `only firm admin can manage client lifecycle`() {
        // clients:manage is granted to no seeded role explicitly — only via
        // FIRM_ADMIN's "*" wildcard. Staff/reader permission sets must fail.
        assertFalse(rbac.check("""["clients:read","clients:write"]""", "clients:manage"))
        assertFalse(rbac.check("""["clients:read"]""", "clients:manage"))
        assertFalse(rbac.check("""[]""", "clients:manage"))
        // FIRM_ADMIN's wildcard grants it.
        assertTrue(rbac.check("""["*"]""", "clients:manage"))
    }

    @Test
    fun `cross-tenant archive throws 404`() {
        withContext()
        mockRequestContext()
        // No lifecycle-row stub → the SELECT scoped to this tenant+firm finds
        // nothing, so a foreign-tenant client id is indistinguishable from a
        // missing one: 404, never 403 (no cross-tenant existence leaks).
        every {
            jdbc.query(
                match { it.contains("previous_status") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any>>>()
            )
        } returns emptyList()

        val ex = runCatching { service.archive(clientId) }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertTrue((ex as org.springframework.web.server.ResponseStatusException).statusCode.value() == 404)
    }

    @Test
    fun `cross-tenant status change throws 404`() {
        withContext()
        mockRequestContext()
        every {
            jdbc.query(
                match { it.contains("previous_status") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any>>>()
            )
        } returns emptyList()

        val ex = runCatching { service.changeStatus(clientId, ChangeClientStatusRequest(status = "INACTIVE")) }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertTrue((ex as org.springframework.web.server.ResponseStatusException).statusCode.value() == 404)
    }

    // ── Archived client listing ─────────────────────────────────────────────

    @Test
    fun `normal listing excludes archived clients`() {
        withContext()
        mockRequestContext()
        // Relaxed mock returns empty result sets; the count + data queries are
        // built from the same WHERE clause, so verifying a query was issued
        // that carries the exclusion predicate proves archived clients are
        // hidden from normal listings.
        service.list(ClientListRequest())

        // Typed RowMapper arg so the verify call targets the same overload
        // the service invokes (JVM erasure makes the other overloads
        // indistinguishable at the mock's boundary).
        verify {
            jdbc.query(
                match { it.contains("COUNT(*)") && it.contains("c.status <> 'ARCHIVED'") },
                any<Map<String, Any>>(),
                any<RowMapper<Long>>()
            )
        }
    }

    @Test
    fun `archived listing shows only archived clients`() {
        withContext()
        mockRequestContext()
        service.list(ClientListRequest(archived = true))

        // archived=true flips the filter to "only ARCHIVED rows" and must not
        // carry the exclusion predicate.
        verify {
            jdbc.query(
                match { it.contains("COUNT(*)") && it.contains("c.status = 'ARCHIVED'") && !it.contains("<>") },
                any<Map<String, Any>>(),
                any<RowMapper<Long>>()
            )
        }
    }
}
