package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.dto.ClientAddressResponse
import com.nexora.core.dto.ClientResponse
import com.nexora.core.dto.UpdateClientRequest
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for [ClientService.update].
 *
 * The jdbc mock is relaxed so un-stubbed lookups return empty. Distinct
 * stubs are keyed by the RowMapper generic type, which mockk disambiguates
 * even under JVM type-erasure:
 *   - RowMapper<Map<String, Any>>  -> "load current state" SELECT
 *   - RowMapper<ClientResponse>    -> "fetch updated row" SELECT
 *   - RowMapper<Int>               -> "duplicate name" EXISTS check
 */
class ClientUpdateServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)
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

    private fun stubCurrentState(name: String = "Acme Ltd",
                                 firmId: String = this.firmId,
                                 emails: List<String> = listOf("info@acme.com"),
                                 clientType: String = "LIMITED_COMPANY",
                                 notes: String? = null) {
        // Explicitly typed mutable map: `notes` is String? so a mapOf literal
        // would infer Map<String, Any?>, but the service stub expects Any.
        val row = mutableMapOf<String, Any>(
            "name" to name,
            "client_type" to clientType,
            "emails" to emails,
            "phone" to "020 1234 5678",
            "address_line1" to "1 High Street",
            "city" to "London",
            "postcode" to "SW1A 1AA",
            "country" to "GB",
            "tenant_id" to tenantId,
            "firm_id" to firmId,
            "created_at" to java.sql.Timestamp.from(java.time.Instant.now())
        )
        if (notes != null) row["notes"] = notes
        // JVM erasure makes all jdbc.query(String, Map, RowMapper) calls look
        // identical at runtime — disambiguate by the SQL text itself.
        every {
            jdbc.query(
                match { it.contains("created_at") && !it.contains("cf.id AS client_file_id") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any>>>()
            )
        } returns listOf(row)
    }

    private fun stubResponseRow(name: String = "Acme Ltd",
                                clientType: String = "LIMITED_COMPANY",
                                emails: List<String> = listOf("new@acme.com")) {
        every {
            jdbc.query(
                match { it.contains("cf.id AS client_file_id") },
                any<Map<String, Any>>(),
                any<RowMapper<ClientResponse>>()
            )
        } returns listOf(
            ClientResponse(
                id = clientId,
                name = name,
                clientType = clientType,
                emails = emails,
                phone = "020 1234 5678",
                address = ClientAddressResponse("1 High Street", "London", "SW1A 1AA", "GB"),
                status = "ACTIVE",
                clientFileId = UUID.randomUUID().toString(),
                createdAt = java.time.Instant.now().toString(),
                updatedAt = java.time.Instant.now().toString()
            )
        )
    }

    // ── Valid update tests ──────────────────────────────────────────────────

    @Test
    fun `valid update returns updated client`() {
        withContext()
        mockRequestContext()
        stubCurrentState()
        stubResponseRow(name = "Acme Ltd Updated")

        val result = service.update(clientId, UpdateClientRequest(name = "Acme Ltd Updated"))

        assertEquals("Acme Ltd Updated", result.name)
    }

    @Test
    fun `update emails preserves name and other fields`() {
        withContext()
        mockRequestContext()
        stubCurrentState()
        stubResponseRow(emails = listOf("a@b.com", "c@d.com"))

        val result = service.update(clientId, UpdateClientRequest(emails = listOf("a@b.com", "c@d.com")))

        assertEquals("Acme Ltd", result.name)
        assertEquals(listOf("a@b.com", "c@d.com"), result.emails)
    }

    @Test
    fun `update preserves unchanged fields`() {
        withContext()
        mockRequestContext()
        stubCurrentState()
        stubResponseRow()

        val result = service.update(clientId, UpdateClientRequest(phone = "020 9999 9999"))

        assertEquals("Acme Ltd", result.name)
        assertEquals("LIMITED_COMPANY", result.clientType)
    }

    @Test
    fun `update records audit event`() {
        withContext()
        mockRequestContext()
        stubCurrentState()
        stubResponseRow()

        service.update(clientId, UpdateClientRequest(name = "New Name"))

        verify { audit.record(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `update accepts all valid client types`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        listOf("LIMITED_COMPANY", "SOLE_TRADER", "PARTNERSHIP").forEach { type ->
            stubResponseRow(clientType = type)
            val result = service.update(clientId, UpdateClientRequest(clientType = type))
            assertEquals(type, result.clientType)
        }
    }

    @Test
    fun `update keeping same name does not conflict`() {
        withContext()
        mockRequestContext()
        stubCurrentState(name = "Acme Ltd")
        stubResponseRow(name = "Acme Ltd")

        val result = service.update(clientId, UpdateClientRequest(name = "Acme Ltd"))

        assertEquals("Acme Ltd", result.name)
    }

    // ── Validation tests ───────────────────────────────────────────────────

    @Test
    fun `update with no fields throws exception`() {
        withContext()
        mockRequestContext()

        val ex = runCatching { service.update(clientId, UpdateClientRequest()) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("At least one field must be provided"))
    }

    @Test
    fun `update with invalid email throws exception`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        val ex = runCatching { service.update(clientId, UpdateClientRequest(emails = listOf("not-an-email"))) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Invalid email format"))
    }

    @Test
    fun `update with duplicate emails throws exception`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        val ex = runCatching { service.update(clientId, UpdateClientRequest(emails = listOf("a@b.com", "A@B.COM"))) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Duplicate email"))
    }

    @Test
    fun `update with empty emails throws exception`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        val ex = runCatching { service.update(clientId, UpdateClientRequest(emails = emptyList())) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("At least one email address is required"))
    }

    @Test
    fun `update with invalid client type throws exception`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        val ex = runCatching { service.update(clientId, UpdateClientRequest(clientType = "INVALID_TYPE")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Invalid client type"))
    }

    // ── Client Database Audit: legacy-type + notes regression ───────────────

    @Test
    fun `field-only update on a legacy-type client succeeds and preserves the legacy type`() {
        withContext()
        mockRequestContext()
        // Pre-V21 client_parties rows migrated into `clients` carry types
        // like INDIVIDUAL / TRADER. A phone-only edit must not be rejected
        // for a type value the request never touched.
        stubCurrentState(clientType = "INDIVIDUAL")
        stubResponseRow(clientType = "INDIVIDUAL")

        val result = service.update(clientId, UpdateClientRequest(phone = "020 9999 9999"))

        assertEquals("INDIVIDUAL", result.clientType)
    }

    @Test
    fun `legacy type can be normalized to a valid PRD type`() {
        withContext()
        mockRequestContext()
        stubCurrentState(clientType = "TRADER")
        stubResponseRow(clientType = "SOLE_TRADER")

        val result = service.update(clientId, UpdateClientRequest(clientType = "SOLE_TRADER"))

        assertEquals("SOLE_TRADER", result.clientType)
    }

    @Test
    fun `omitted notes are preserved on a partial update`() {
        withContext()
        mockRequestContext()
        stubCurrentState(notes = "keep me")
        stubResponseRow()

        val updateSlots = mutableListOf<Map<String, Any>>()
        every { jdbc.update(any(), capture(updateSlots)) } returns 1

        service.update(clientId, UpdateClientRequest(phone = "020 9999 9999"))

        val updateParams = updateSlots.firstOrNull { it.containsKey("notes") }
        assertNotNull(updateParams, "the UPDATE should write the notes column")
        assertEquals("keep me", updateParams["notes"])
    }

    @Test
    fun `an explicit blank notes value clears the field`() {
        withContext()
        mockRequestContext()
        stubCurrentState(notes = "old note")
        stubResponseRow()

        val updateSlots = mutableListOf<Map<String, Any>>()
        every { jdbc.update(any(), capture(updateSlots)) } returns 1

        service.update(clientId, UpdateClientRequest(notes = "   "))

        val updateParams = updateSlots.firstOrNull { it.containsKey("notes") }
        assertNotNull(updateParams)
        assertEquals(null, updateParams["notes"])
    }

    @Test
    fun `update with invalid postcode throws exception`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        val ex = runCatching { service.update(clientId, UpdateClientRequest(postcode = "INVALID!!!")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("Invalid postcode format"))
    }

    @Test
    fun `update with invalid country throws exception`() {
        withContext()
        mockRequestContext()
        stubCurrentState()

        val ex = runCatching { service.update(clientId, UpdateClientRequest(country = "USA")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("2-letter ISO code"))
    }

    // ── Access control tests ───────────────────────────────────────────────

    @Test
    fun `update nonexistent client throws 404`() {
        withContext()
        mockRequestContext()
        // No current-state stubbed → relaxed mock returns empty → 404.

        val ex = runCatching { service.update(clientId, UpdateClientRequest(name = "New Name")) }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertTrue((ex as org.springframework.web.server.ResponseStatusException).statusCode.value() == 404)
    }

    @Test
    fun `update with invalid UUID format throws exception`() {
        withContext()
        mockRequestContext()

        val ex = runCatching { service.update("not-a-uuid", UpdateClientRequest(name = "New Name")) }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException || ex is org.springframework.web.server.ResponseStatusException)
    }

    @Test
    fun `update with cross-firm client throws 403`() {
        withContext()
        mockRequestContext()
        stubCurrentState(firmId = "ZZZZZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZZZZZZZZZ")

        val ex = runCatching { service.update(clientId, UpdateClientRequest(name = "Hacked Name")) }.exceptionOrNull()
        assertTrue(ex is org.springframework.web.server.ResponseStatusException)
        assertTrue((ex as org.springframework.web.server.ResponseStatusException).statusCode.value() == 403)
    }

    @Test
    fun `update with duplicate name throws CONFLICT`() {
        withContext()
        mockRequestContext()
        stubCurrentState(name = "Acme Ltd")
        // Name changes to one that already exists → the duplicate EXISTS check
        // (SELECT 1 ... LOWER(name) = LOWER(:name) ... id != :cid) returns a hit.
        every {
            jdbc.query(
                match { it.contains("LOWER(name) = LOWER") },
                any<Map<String, Any>>(),
                any<RowMapper<Int>>()
            )
        } returns listOf(1)

        val ex = runCatching { service.update(clientId, UpdateClientRequest(name = "Existing Client Name")) }.exceptionOrNull()
        assertTrue(ex is com.nexora.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("already exists"))
    }
}
