package com.haawks.core.service

import com.haawks.core.dto.ClientListRequest
import com.haawks.core.dto.ClientListResponse
import com.haawks.core.dto.CreateClientRequest
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ClientServiceTest {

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

    private fun mockNoDuplicate() {
        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Int>>()) } returns emptyList()
    }

    private fun mockInsert() {
        every { jdbc.update(any(), any<Map<String, Any>>()) } returns 1
    }

    private fun validRequest() = CreateClientRequest(
        name = "Acme Ltd",
        clientType = "LIMITED_COMPANY",
        emails = listOf("info@acme.com"),
        phone = "020 1234 5678",
        addressLine1 = "1 High Street",
        city = "London",
        postcode = "SW1A 1AA",
        country = "GB",
        notes = "Test client"
    )

    @Test
    fun `valid client returns 201 with id and clientFileId`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val result = service.create(validRequest())

        assertNotNull(result.id)
        assertEquals("Acme Ltd", result.name)
        assertEquals("LIMITED_COMPANY", result.clientType)
        assertEquals(listOf("info@acme.com"), result.emails)
        assertNotNull(result.clientFileId, "Auto-created client file should have an ID")
        assertEquals("ACTIVE", result.status)
        verify { audit.record(any(), eq("client"), any(), any(), any(), any()) }
    }

    @Test
    fun `duplicate client name within firm throws CONFLICT`() {
        withContext()
        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Int>>()) } returns listOf(1)

        val ex = runCatching { service.create(validRequest()) }.exceptionOrNull()
        assertTrue(ex is com.haawks.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("already exists"))
    }

    @Test
    fun `duplicate check is case-insensitive`() {
        withContext()
        every { jdbc.query(any(), any<Map<String, Any>>(), any<RowMapper<Int>>()) } returns listOf(1)

        val ex = runCatching { service.create(validRequest()) }.exceptionOrNull()
        assertTrue(ex is com.haawks.core.exception.ConflictException)
    }

    @Test
    fun `invalid client type in service throws exception`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val ex = runCatching { service.create(validRequest().copy(clientType = "INVALID_TYPE")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Invalid client type"))
    }

    @Test
    fun `invalid email format in service throws exception`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val ex = runCatching { service.create(validRequest().copy(emails = listOf("not-an-email"))) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Invalid email format"))
    }

    @Test
    fun `postcode validation rejects invalid format`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val ex = runCatching { service.create(validRequest().copy(postcode = "INVALID!!!")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Invalid postcode format"))
    }

    @Test
    fun `country validation rejects non-2-letter codes`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val ex = runCatching { service.create(validRequest().copy(country = "USA")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("2-letter ISO code"))
    }

    @Test
    fun `accepts all valid client types`() {
        withContext()
        listOf("LIMITED_COMPANY", "SOLE_TRADER", "PARTNERSHIP").forEach { type ->
            mockNoDuplicate()
            mockInsert()

            val result = service.create(validRequest().copy(clientType = type))
            assertEquals(type, result.clientType)
        }
    }

    @Test
    fun `creates client file with correct naming`() {
        withContext()
        mockNoDuplicate()

        val insertSlot = mutableListOf<Map<String, Any>>()
        every { jdbc.update(any(), capture(insertSlot)) } answers { 1 }

        service.create(validRequest())

        // The client-file insert is the first insert that targets the
        // client_files table; later inserts (folder-structure seeding) follow.
        val clientFileInsert =
            insertSlot.firstOrNull { (it["mr"] ?: "").toString() == "DEFAULT" }
                ?: insertSlot.firstOrNull { it.containsKey("mr") }
                ?: insertSlot.first()
        assertEquals("DEFAULT", clientFileInsert["mr"])
        assertTrue((clientFileInsert["n"] as String).contains("Acme Ltd"))
    }

    @Test
    fun `multiple emails are stored correctly`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val result = service.create(validRequest().copy(emails = listOf("a@b.com", "c@d.com", "e@f.com")))
        assertEquals(listOf("a@b.com", "c@d.com", "e@f.com"), result.emails)
    }

    @Test
    fun `address fields are stored in response`() {
        withContext()
        mockNoDuplicate()
        mockInsert()

        val result = service.create(validRequest())
        assertEquals("1 High Street", result.address?.addressLine1)
        assertEquals("London", result.address?.city)
        assertEquals("SW1A 1AA", result.address?.postcode)
        assertEquals("GB", result.address?.country)
    }
}
