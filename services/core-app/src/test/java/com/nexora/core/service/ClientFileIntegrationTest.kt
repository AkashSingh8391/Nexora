package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.dto.ClientFileFolderResponse
import com.nexora.core.dto.ClientFileResponse
import com.nexora.core.dto.CreateClientFileRequest
import com.nexora.core.exception.AccessDeniedException
import com.nexora.core.exception.ConflictException
import com.nexora.core.exception.NotFoundException
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.web.context.request.RequestContextHolder
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Phase 5: client-file integration tests.
 *
 * Covers the spec matrix:
 *  - Get Client File (with folders)
 *  - Client without a Client File (self-healing creates one)
 *  - Duplicate dedicated Client File prevention
 *  - Invalid / missing Client ID (404, no cross-tenant leak)
 *  - Cross-tenant access (scoped lookups return nothing → 404)
 *  - Staff assignment access (grant required; admin wildcard bypasses)
 *
 * Invalid Client File ID: malformed UUIDs fail Spring's path-variable
 * binding (java.util.UUID) before reaching the service → 400; that layer
 * is covered by the controller signature, not here.
 */
class ClientFileIntegrationTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val grantService: ClientFileGrantService = mockk()
    private val evidence: EvidenceExportService = mockk(relaxed = true)
    // Phase-3 storage + upload/download plumbing (relaxed: these paths are
    // exercised by the dedicated UploadDownloadTest, not this file's suite).
    private val wasabi: com.nexora.core.storage.WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val txManager: org.springframework.transaction.PlatformTransactionManager = mockk(relaxed = true)
    private val multipartProperties =
        org.springframework.boot.servlet.autoconfigure.MultipartProperties().apply {
            maxFileSize = org.springframework.util.unit.DataSize.ofMegabytes(25L)
            maxRequestSize = org.springframework.util.unit.DataSize.ofMegabytes(30L)
        }
    private val outboxStore: com.nexora.core.email.OutboxEventStore = mockk(relaxed = true)
    private val service =
        ClientFileService(jdbc, grantService, evidence, wasabi, audit, txManager, multipartProperties, outboxStore)

    private val clientId = "550e8400-e29b-41d4-a716-446655440000"
    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val fileId = "dddddddd-dddd-dddd-dddd-dddddddddddd"

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun withContext() {
        TenantContext.set(tenantId, firmId)
    }

    private fun mockRequestContext(perms: List<String>) {
        mockkStatic(RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns jacksonObjectMapper().writeValueAsString(perms)
        every { mockRequest.getAttribute("X-User-ID") } returns userId
        every { mockAttrs.request } returns mockRequest
        every { RequestContextHolder.getRequestAttributes() } returns mockAttrs
    }

    private fun clientFileResponse(): ClientFileResponse =
        ClientFileResponse(
            id = fileId,
            clientId = clientId,
            matterRef = "DEFAULT",
            name = "Default File - Acme",
            description = "Auto-created dedicated client file",
            classification = null,
            tags = emptyList(),
            createdAt = Instant.now()
        )

    /** Client-name lookup (relationship verification), by SQL content. */
    private fun stubClientExists(name: String = "Acme") {
        every {
            jdbc.query(
                match { it.contains("SELECT c.name FROM tenant_common.clients") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf(name)
    }

    /** BUG-1 ownership guard: the referenced client belongs to this caller's
     *  tenant + firm, so create() may proceed past the client-existence check. */
    private fun stubClientOwned() {
        every {
            jdbc.query(
                match { it.contains("SELECT 1 FROM tenant_common.clients") },
                any<Map<String, Any>>(),
                any<RowMapper<Int>>()
            )
        } returns listOf(1)
    }

    /** Find-dedicated-file lookup returning the existing file. */
    private fun stubDedicatedFileExists() {
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString(fileId))
    }

    private fun stubFileRow() {
        every {
            jdbc.query(
                match { it.contains("cf.id, cf.client_id, cf.matter_ref") },
                any<Map<String, Any>>(),
                any<RowMapper<ClientFileResponse>>()
            )
        } returns listOf(clientFileResponse())
    }

    private fun stubFolders(vararg folders: ClientFileFolderResponse) {
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<ClientFileFolderResponse>>()
            )
        } returns folders.toList()
    }

    // ── Get Client File ─────────────────────────────────────────────────────

    @Test
    fun `get client file returns the dedicated file with its folders`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubClientExists()
        stubDedicatedFileExists()
        stubFileRow()
        stubFolders(
            ClientFileFolderResponse("11111111-0000-0000-0000-000000000001", "Documents", null, "Documents", 0)
        )

        val result = service.getByClient(UUID.fromString(clientId))

        assertEquals(fileId, result.id)
        assertEquals(clientId, result.clientId)
        assertEquals("DEFAULT", result.matterRef)
        assertEquals(1, result.folders.size)
        assertEquals("Documents", result.folders.first().name)
    }

    @Test
    fun `client without a client file gets one created`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubClientExists()
        // No existing dedicated file: the find-lookup returns nothing and the
        // INSERT succeeds.
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns emptyList()
        val insertParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.client_files") }, capture(insertParams)) } returns 1
        stubFileRow()
        stubFolders()

        service.getByClient(UUID.fromString(clientId))

        val params = insertParams.captured
        assertEquals(UUID.fromString(clientId), params["cid"])
        assertEquals(UUID.fromString(tenantId), params["tid"])
        assertEquals(UUID.fromString(firmId), params["fid"])
        // The new file id becomes the response's subject.
        assertTrue(params["id"] is UUID, "the created file must carry a generated UUID id")
    }

    // ── Duplicate prevention ────────────────────────────────────────────────

    @Test
    fun `duplicate dedicated client file is rejected`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubClientOwned()
        every {
            jdbc.query(
                match { it.contains("SELECT 1 FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<Int>>()
            )
        } returns listOf(1)

        val ex = runCatching {
            service.create(
                CreateClientFileRequest(clientId = clientId, matterRef = "DEFAULT", name = "Another default")
            )
        }.exceptionOrNull()

        assertTrue(ex is ConflictException)
        assertTrue(ex.message!!.contains("already has a dedicated"))
    }

    @Test
    fun `non-default client files remain allowed`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubClientOwned()
        // The duplicate check only fires for matter_ref DEFAULT, so a
        // non-default create must NOT issue the SELECT-1 probe.
        val request = CreateClientFileRequest(clientId = clientId, matterRef = "MATTER-9", name = "Matter 9")

        val result = service.create(request)

        assertEquals(request.clientId, result.clientId)
        assertEquals("MATTER-9", result.matterRef)
        verify(exactly = 0) {
            jdbc.query(
                match { it.contains("SELECT 1 FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<Int>>()
            )
        }
    }

    // ── BUG-1 ownership regression: create on a foreign client ───────────────
    //
    // The referenced client must belong to the caller's own tenant + firm. A
    // wildcard caller from tenant A can no longer create a client file on
    // tenant B's client: the client-existence lookup (tenant+firm-qualified)
    // returns zero rows → 404, and the client_files INSERT never runs.

    @Test
    fun `cross-tenant or cross-firm client id create is rejected with 404 and no insert`() {
        withContext()
        mockRequestContext(listOf("*"))
        // Foreign/unknown client: the tenant+firm-qualified ownership lookup
        // finds no row (the relaxed jdbc default returns an empty list).
        val insertParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.client_files") }, capture(insertParams)) } returns 1

        val ex = runCatching {
            service.create(CreateClientFileRequest(clientId = clientId, matterRef = "MATTER-9", name = "Cross-tenant file"))
        }.exceptionOrNull()

        assertTrue(ex is NotFoundException, "foreign client must 404, got ${ex?.let { it::class.simpleName }}")
        assertTrue(ex!!.message!!.contains("Client $clientId not found"))
        // The guard fires BEFORE the insert: no client_files row was written.
        verify(exactly = 0) {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.client_files") }, any<Map<String, Any>>())
        }
    }

    // ── Invalid / cross-tenant ──────────────────────────────────────────────

    @Test
    fun `missing or foreign-tenant client id throws 404`() {
        withContext()
        mockRequestContext(listOf("*"))
        // The client lookup is scoped to this tenant + firm; a foreign-tenant
        // client id produces zero rows → 404 (never a cross-tenant read).
        every {
            jdbc.query(
                match { it.contains("SELECT c.name FROM tenant_common.clients") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns emptyList()

        val ex = runCatching { service.getByClient(UUID.fromString(clientId)) }.exceptionOrNull()
        assertTrue(ex is NoSuchElementException)
        assertTrue(ex.message!!.contains("Client not found"))
    }

    @Test
    fun `dedicated file lookup is tenant and firm scoped`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubClientExists()
        val probe = mutableListOf<Map<String, Any>>()
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") },
                capture(probe),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString(fileId))
        stubFileRow()
        stubFolders()

        service.getByClient(UUID.fromString(clientId))

        val params = probe.single()
        assertEquals(UUID.fromString(tenantId), params["tid"])
        assertEquals(UUID.fromString(firmId), params["fid"])
        assertEquals(UUID.fromString(clientId), params["cid"])
    }

    // ── Staff assignment access ─────────────────────────────────────────────

    @Test
    fun `staff without a client file grant is denied`() {
        withContext()
        mockRequestContext(listOf("client_file:read"))
        every { grantService.isStatusActive(userId) } returns true
        every { grantService.hasAccess(userId, fileId, "read") } returns false
        stubClientExists()
        stubDedicatedFileExists()

        val ex = runCatching { service.getByClient(UUID.fromString(clientId)) }.exceptionOrNull()
        assertTrue(ex is AccessDeniedException)
        // getByClient denies via requireFileAccess (the write-access message);
        // "No client-file grant" belongs to the sibling enforceObjectGrant path.
        assertTrue(ex.message!!.contains("You don't have write access to this client file"))
    }

    @Test
    fun `staff with a client file grant has access`() {
        withContext()
        mockRequestContext(listOf("client_file:read"))
        every { grantService.isStatusActive(userId) } returns true
        every { grantService.hasAccess(userId, fileId, "read") } returns true
        stubClientExists()
        stubDedicatedFileExists()
        stubFileRow()
        stubFolders()

        val result = service.getByClient(UUID.fromString(clientId))

        assertEquals(fileId, result.id)
    }

    @Test
    fun `deactivated staff are denied even with a grant`() {
        withContext()
        mockRequestContext(listOf("client_file:read"))
        every { grantService.isStatusActive(userId) } returns false
        stubClientExists()
        stubDedicatedFileExists()

        val ex = runCatching { service.getByClient(UUID.fromString(clientId)) }.exceptionOrNull()
        assertTrue(ex is AccessDeniedException)
        assertTrue(ex.message!!.contains("deactivated"))
    }
}
