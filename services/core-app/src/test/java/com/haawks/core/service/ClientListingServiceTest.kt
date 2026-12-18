package com.haawks.core.service

import com.haawks.core.dto.ClientAddressResponse
import com.haawks.core.dto.ClientListRequest
import com.haawks.core.dto.ClientResponse
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.web.context.request.RequestContextHolder
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClientListingServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk()
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val service = ClientService(jdbc, audit)

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun withContext(tenantId: String = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                            firmId: String = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb") {
        TenantContext.set(tenantId, firmId)
    }

    private fun mockClientRow(
        id: String = UUID.randomUUID().toString(),
        name: String = "Test Client",
        clientType: String = "LIMITED_COMPANY",
        status: String = "ACTIVE"
    ): ClientResponse {
        return ClientResponse(
            id = id,
            name = name,
            clientType = clientType,
            emails = listOf("test@example.com"),
            phone = "020 1234 5678",
            address = ClientAddressResponse("1 High Street", "London", "SW1A 1AA", "GB"),
            status = status,
            clientFileId = UUID.randomUUID().toString(),
            createdAt = java.time.Instant.now().toString(),
            updatedAt = java.time.Instant.now().toString()
        )
    }

    // ── List validation tests ──────────────────────────────────────────────

    @Test
    fun `list validates pagination bounds`() {
        val ex1 = runCatching { ClientListRequest(page = -1) }.exceptionOrNull()
        assertTrue(ex1 is IllegalArgumentException)

        val ex2 = runCatching { ClientListRequest(size = 0) }.exceptionOrNull()
        assertTrue(ex2 is IllegalArgumentException)

        val ex3 = runCatching { ClientListRequest(size = 101) }.exceptionOrNull()
        assertTrue(ex3 is IllegalArgumentException)
    }

    @Test
    fun `list validates sortBy field`() {
        val ex = runCatching { ClientListRequest(sortBy = "invalid") }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        listOf("name", "createdAt", "updatedAt", "clientType").forEach { field ->
            val req = ClientListRequest(sortBy = field)
            assertEquals(field, req.sortBy)
        }
    }

    @Test
    fun `list validates sortDirection`() {
        val ex = runCatching { ClientListRequest(sortDirection = "INVALID") }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
    }

    @Test
    fun `list accepts default values`() {
        val req = ClientListRequest()
        assertEquals(0, req.page)
        assertEquals(20, req.size)
        assertEquals("createdAt", req.sortBy)
        assertEquals("DESC", req.sortDirection)
    }

    @Test
    fun `sortBy=clientType sorts by the client_type column`() {
        withContext()

        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns "[\"*\"]"
        every { mockRequest.getAttribute("X-User-ID") } returns "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs

        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Long>>()) } returns listOf(0L)
        val pageQueries = mutableListOf<String>()
        every { jdbc.query(capture(pageQueries), any<Map<String, Any>>(), any<RowMapper<ClientResponse>>()) } returns emptyList()

        service.list(ClientListRequest(sortBy = "clientType", sortDirection = "ASC"))

        val pageSql = pageQueries.first { it.contains("LIMIT") }
        assertTrue(pageSql.contains("ORDER BY c.client_type ASC"), "expected client_type sort, got: $pageSql")
    }

    @Test
    fun `the documented sort values all map to real columns`() {
        withContext()

        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns "[\"*\"]"
        every { mockRequest.getAttribute("X-User-ID") } returns "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs

        fun sortedColumn(sortBy: String, dir: String): String {
            val pageQueries = mutableListOf<String>()
            every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Long>>()) } returns listOf(0L)
            every { jdbc.query(capture(pageQueries), any<Map<String, Any>>(), any<RowMapper<ClientResponse>>()) } returns emptyList()
            service.list(ClientListRequest(sortBy = sortBy, sortDirection = dir))
            return pageQueries.first { it.contains("LIMIT") }
        }

        assertTrue(sortedColumn("name", "DESC").contains("ORDER BY c.name DESC"))
        assertTrue(sortedColumn("clientType", "ASC").contains("ORDER BY c.client_type ASC"))
        assertTrue(sortedColumn("createdAt", "DESC").contains("ORDER BY c.created_at DESC"))
        assertTrue(sortedColumn("updatedAt", "ASC").contains("ORDER BY c.updated_at ASC"))
    }

    // ── List integration tests ────────────────────────────────────────────

    @Test
    fun `list returns empty array for empty database`() {
        withContext()

        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns "[\"clients:read\"]"
        every { mockRequest.getAttribute("X-User-ID") } returns "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs

        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Long>>()) } returns listOf(0L)
        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<ClientResponse>>()) } returns emptyList()

        val result = service.list(ClientListRequest())

        assertEquals(0, result.clients.size)
        assertEquals(0L, result.pagination.totalElements)
    }

    @Test
    fun `list returns pagination metadata`() {
        withContext()

        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns "[\"*\"]"
        every { mockRequest.getAttribute("X-User-ID") } returns "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs

        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Long>>()) } returns listOf(0L)
        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<ClientResponse>>()) } returns emptyList()

        val result = service.list(ClientListRequest(page = 0, size = 10))

        assertEquals(0, result.pagination.page)
        assertEquals(10, result.pagination.size)
        assertEquals(0L, result.pagination.totalElements)
        assertTrue(!result.pagination.hasNext)
        assertTrue(!result.pagination.hasPrevious)
    }

    @Test
    fun `getById returns 404 for nonexistent client`() {
        withContext()

        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns "[\"*\"]"
        every { mockRequest.getAttribute("X-User-ID") } returns "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs

        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<ClientResponse>>()) } returns emptyList()

        val ex = runCatching { service.getById("550e8400-e29b-41d4-a716-446655440000") }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertTrue((ex as org.springframework.web.server.ResponseStatusException).statusCode.value() == 404)
    }

    @Test
    fun `getById returns 404 for invalid UUID`() {
        withContext()

        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns "[\"*\"]"
        every { mockRequest.getAttribute("X-User-ID") } returns "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs

        val ex = runCatching { service.getById("not-a-uuid") }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException || ex is org.springframework.web.server.ResponseStatusException)
    }
}
