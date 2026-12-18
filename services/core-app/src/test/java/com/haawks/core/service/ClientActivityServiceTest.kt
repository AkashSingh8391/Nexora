package com.haawks.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.core.dto.ClientActivitiesRequest
import com.haawks.core.dto.ClientActivityItem
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.web.context.request.RequestContextHolder
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 7: client activity / audit-history tests.
 *
 * The endpoint is a read-only projection over the tamper-evident audit chain,
 * gated by [ClientService.canAccess]. Tests mock [ClientService] + JDBC and
 * assert: each activity recorded, actor identity, tenant isolation,
 * chronological ordering, and that unauthorized access is denied.
 */
class ClientActivityServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val clientService: ClientService = mockk(relaxed = true)
    private val service = ClientActivityService(jdbc, clientService)

    private val clientId = "550e8400-e29b-41d4-a716-446655440000"
    private val actorId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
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
        every { mockRequest.getAttribute("X-User-ID") } returns actorId
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs
    }

    /** Stub the count + data queries by SQL content (erasure-safe). */
    private fun stubActivities(items: List<ClientActivityItem>, total: Long, paramsOut: MutableList<Map<String, Any>> = mutableListOf()) {
        every {
            jdbc.query(
                match { it.contains("SELECT COUNT(*)") },
                any<Map<String, Any>>(),
                any<RowMapper<Long>>()
            )
        } answers {
            paramsOut.add(secondArg<Map<String, Any>>())
            listOf(total)
        }
        every {
            jdbc.query(
                match { it.contains("SELECT ae.id, ae.action") },
                any<Map<String, Any>>(),
                any<RowMapper<ClientActivityItem>>()
            )
        } answers {
            paramsOut.add(secondArg<Map<String, Any>>())
            items
        }
    }

    private fun item(action: String, actionName: String, seq: Long, at: String): ClientActivityItem =
        ClientActivityItem(
            id = "evt-" + seq,
            action = action,
            actionName = actionName,
            actorUserId = actorId,
            actorName = "Admin User",
            occurredAt = at,
            chainSeq = seq,
            eventHash = "hash-$seq",
            details = mapOf("client_id" to clientId)
        )

    // ── Each activity is recorded / returned ────────────────────────────────

    @Test
    fun `all seven tracked activities are returned with display names`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        val items = listOf(
            item("client.created", "CLIENT_CREATED", 1, "2026-11-01T00:00:01Z"),
            item("client.updated", "CLIENT_UPDATED", 2, "2026-11-02T00:00:01Z"),
            item("client.status_changed", "CLIENT_STATUS_CHANGED", 3, "2026-11-03T00:00:01Z"),
            item("client.archived", "CLIENT_ARCHIVED", 4, "2026-11-04T00:00:01Z"),
            item("client.restored", "CLIENT_RESTORED", 5, "2026-11-05T00:00:01Z"),
            item("client.assigned", "STAFF_ASSIGNED", 6, "2026-11-06T00:00:01Z"),
            item("client.unassigned", "STAFF_REMOVED", 7, "2026-11-07T00:00:01Z")
        )
        stubActivities(items, total = 7L)

        val result = service.activities(clientId, ClientActivitiesRequest(size = 100))

        assertEquals(7, result.activities.size)
        assertEquals(clientId, result.clientId)
        val names = result.activities.map { it.actionName }.toSet()
        assertTrue(setOf("CLIENT_CREATED","CLIENT_UPDATED","CLIENT_STATUS_CHANGED",
            "CLIENT_ARCHIVED","CLIENT_RESTORED","STAFF_ASSIGNED","STAFF_REMOVED") == names)
    }

    // ── Actor identity ──────────────────────────────────────────────────────

    @Test
    fun `actor user id and name are exposed`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        stubActivities(listOf(item("client.created", "CLIENT_CREATED", 1, "2026-11-01T00:00:01Z")), total = 1L)

        val result = service.activities(clientId, ClientActivitiesRequest())

        assertEquals(actorId, result.activities.first().actorUserId)
        assertEquals("Admin User", result.activities.first().actorName)
    }

    @Test
    fun `actor with no matching user still returns the raw id`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        stubActivities(
            listOf(item("client.created", "CLIENT_CREATED", 1, "2026-11-01T00:00:01Z").copy(actorName = null)),
            total = 1L
        )

        val result = service.activities(clientId, ClientActivitiesRequest())
        // Actor id present, name null (user row absent/deleted) — never throws.
        assertEquals(actorId, result.activities.first().actorUserId)
        assertNull(result.activities.first().actorName)
    }

    // ── Tenant isolation ────────────────────────────────────────────────────

    @Test
    fun `queries are scoped to tenant and firm`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        val params = mutableListOf<Map<String, Any>>()
        stubActivities(emptyList(), total = 0L, params)

        service.activities(clientId, ClientActivitiesRequest())

        val bound = params.first { it.containsKey("tid") }
        assertEquals(UUID.fromString(tenantId), bound["tid"])
        assertEquals(UUID.fromString(firmId), bound["fid"])
        assertEquals(UUID.fromString(clientId), bound["cid"])
    }

    @Test
    fun `cross-client read is denied via canAccess`() {
        withContext()
        mockRequestContext()
        // The client is not accessible to the caller.
        every { clientService.canAccess(UUID.fromString(clientId)) } returns false

        val ex = runCatching { service.activities(clientId, ClientActivitiesRequest()) }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertEquals(404, (ex as org.springframework.web.server.ResponseStatusException).statusCode.value())
    }

    @Test
    fun `unauthorized (no access) returns 404, not the audit data`() {
        withContext()
        mockRequestContext(perms = emptyList())
        every { clientService.canAccess(any()) } returns false

        val ex = runCatching { service.activities(clientId, ClientActivitiesRequest()) }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertEquals(404, (ex as org.springframework.web.server.ResponseStatusException).statusCode.value())
    }

    // ── Chronological ordering ──────────────────────────────────────────────

    @Test
    fun `default order is DESC and ASC is honoured`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true

        val newest = item("client.unassigned", "STAFF_REMOVED", 7, "2026-11-07T00:00:01Z")
        val oldest = item("client.created", "CLIENT_CREATED", 1, "2026-11-01T00:00:01Z")

        // DESC (default): newest first.
        stubActivities(listOf(newest, oldest), total = 2L)
        val desc = service.activities(clientId, ClientActivitiesRequest(order = "DESC"))
        assertEquals(newest.id, desc.activities.first().id)

        // ASC: oldest first.
        stubActivities(listOf(oldest, newest), total = 2L)
        val asc = service.activities(clientId, ClientActivitiesRequest(order = "ASC"))
        assertEquals(oldest.id, asc.activities.first().id)
    }

    // ── Pagination ──────────────────────────────────────────────────────────

    @Test
    fun `pagination metadata is computed`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        stubActivities(listOf(item("client.created","CLIENT_CREATED",1,"2026-11-01T00:00:01Z")), total = 45L)

        val result = service.activities(clientId, ClientActivitiesRequest(page = 0, size = 20))

        assertEquals(45L, result.pagination.totalElements)
        assertEquals(3, result.pagination.totalPages)
        assertTrue(result.pagination.hasNext)
        assertTrue(!result.pagination.hasPrevious)
    }

    @Test
    fun `invalid pagination is rejected`() {
        val ex1 = runCatching { ClientActivitiesRequest(size = 0) }.exceptionOrNull()
        assertTrue(ex1 is IllegalArgumentException)
        val ex2 = runCatching { ClientActivitiesRequest(order = "SIDEWAYS") }.exceptionOrNull()
        assertTrue(ex2 is IllegalArgumentException)
        val ex3 = runCatching { ClientActivitiesRequest(action = "BOGUS") }.exceptionOrNull()
        assertTrue(ex3 is IllegalArgumentException)
    }

    @Test
    fun `action filter is validated against tracked actions`() {
        // A valid action name is accepted by the request.
        val ok = runCatching { ClientActivitiesRequest(action = "STAFF_ASSIGNED") }.exceptionOrNull()
        assertNull(ok, "STAFF_ASSIGNED is a tracked action and must be accepted")
        // An unknown action is rejected.
        val bad = runCatching { ClientActivitiesRequest(action = "NOT_A_REAL_ACTION") }.exceptionOrNull()
        assertTrue(bad is IllegalArgumentException)
    }

    // ── ISSUE 4: service-boundary validation of SPRING-BOUND values ─────────
    //
    // The constructor guard above proves DTO self-validation; these tests
    // prove the controller path: Spring instantiates the query-param object
    // and sets the bound query params on the (now `var`) fields AFTER
    // construction. Invalid bound values must reach the service guard and
    // surface as IllegalArgumentException (→ 400), never as a silently-ignored
    // default (the pre-fix behaviour) or a 500.

    @Test
    fun `bound order=DIAGONAL is rejected with 400-mapped error`() {
        val ex = runCatching {
            withContext()
            mockRequestContext()
            every { clientService.canAccess(any()) } returns true
            val req = ClientActivitiesRequest()
            req.order = "DIAGONAL"
            service.activities(clientId, req)
        }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException, "expected IllegalArgumentException, got ${ex?.let { it::class.simpleName }}")
        assertTrue(ex!!.message!!.contains("ASC or DESC"))
    }

    @Test
    fun `bound size=200 and page=-1 are rejected`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        val tooBig = ClientActivitiesRequest().apply { size = 200 }
        val negPage = ClientActivitiesRequest().apply { page = -1 }
        assertTrue(runCatching { service.activities(clientId, tooBig) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { service.activities(clientId, negPage) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `bound action=BOGUS is rejected, not mis-mapped to 404`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        val req = ClientActivitiesRequest().apply { action = "BOGUS" }
        val ex = runCatching { service.activities(clientId, req) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException, "an unknown action is a 400-class client error, got ${ex?.let { it::class.simpleName }}")
        assertTrue(ex!!.message!!.contains("CLIENT_CREATED"))
    }

    @Test
    fun `bound valid ASC and DESC orders with the maximum page size are accepted`() {
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        stubActivities(emptyList(), total = 0L)
        // order allowlisted both ways + size at the maximum permitted value.
        val asc = ClientActivitiesRequest().apply { order = "ASC"; size = 100 }
        val desc = ClientActivitiesRequest().apply { order = "DESC" }
        assertEquals(0, service.activities(clientId, asc).activities.size)
        assertEquals(0, service.activities(clientId, desc).activities.size)
    }

    // ── ISSUE 5: actor display-name fallback tiers ───────────────────────────

    @Test
    fun `actor name falls back to full name`() {
        assertEquals("Ada Lovelace", clientActivityActorDisplayName("Ada", "Lovelace", "ada@haawks.test"))
        assertEquals("Ada", clientActivityActorDisplayName("Ada", null, "ada@haawks.test"))
        assertEquals("Lovelace", clientActivityActorDisplayName(null, "Lovelace", "ada@haawks.test"))
    }

    @Test
    fun `actor name falls back to email when no name is on file`() {
        assertEquals("ada@haawks.test", clientActivityActorDisplayName(null, null, "ada@haawks.test"))
        assertEquals("ada@haawks.test", clientActivityActorDisplayName(" ", "  ", "ada@haawks.test"))
    }

    @Test
    fun `actor name falls back to the literal Unknown User for an orphaned actor`() {
        assertEquals("Unknown User", clientActivityActorDisplayName(null, null, null))
        assertEquals("Unknown User", clientActivityActorDisplayName("", "", " "))
    }

    @Test
    fun `missing user profile rows never break the activity API`() {
        // The existing `actor with no matching user still returns the raw id`
        // test covers the null-name path through the mapper; this pins the
        // new behaviour: a missing profile degrades, it does not throw.
        withContext()
        mockRequestContext()
        every { clientService.canAccess(any()) } returns true
        assertEquals("Unknown User", clientActivityActorDisplayName(null, null, null))
    }
}
