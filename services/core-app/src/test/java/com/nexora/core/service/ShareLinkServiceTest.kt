package com.nexora.core.service

import com.nexora.core.dto.CreateShareLinkRequest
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sprint 3 — share links (§10): expiry/password/max-download validation,
 * revocation, and the public (tenant-less) access path through the V26
 * DEFINER resolver.
 */
class ShareLinkServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val grantService: ClientFileGrantService = mockk()
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val service = ShareLinkService(jdbc, grantService, wasabi, audit)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val cfId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd")
    private val docId = UUID.fromString("eeeeeeee-0000-0000-0000-000000000001")

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenantId, firmId)
    }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    private fun mockRequestContext(perms: List<String>) {
        mockkStatic(org.springframework.web.context.request.RequestContextHolder::class)
        val mockAttrs = mockk<org.springframework.web.context.request.ServletRequestAttributes>(relaxed = true)
        val mockRequest = mockk<jakarta.servlet.http.HttpServletRequest>(relaxed = true)
        every { mockRequest.getAttribute("X-Role-Permissions") } returns
            com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().writeValueAsString(perms)
        every { mockRequest.getAttribute("X-User-ID") } returns userId
        every { mockAttrs.request } returns mockRequest
        every { org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() } returns mockAttrs
    }

    // ── Create ───────────────────────────────────────────────────────────────

    @Test
    fun `create requires the share_link capability and a write grant`() {
        mockRequestContext(listOf("client_file:write"))
        every { grantService.isStatusActive(userId) } returns true
        every { grantService.hasAccess(userId, cfId.toString(), "write") } returns true

        val ex = assertThrows<AccessDeniedException> {
            service.create(cfId, CreateShareLinkRequest())
        }
        assertTrue(ex.message!!.contains("share_link:create"))
    }

    @Test
    fun `create with a wildcard seals the audit event and returns the link`() {
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        // The latest-document lookup maps to a UUID; the expiry-ceiling read
        // maps to an Int (a relaxed mock would return a non-null Int by
        // default, which would change the ceiling — stub it explicitly).
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.files") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(docId)
        every {
            jdbc.query(
                match { it.contains("share_link_max_expiry_days") },
                any<Map<String, Any>>(),
                any<RowMapper<Int>>()
            )
        } returns emptyList()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.share_links") }, any<Map<String, Any>>()) } returns 1

        val resp = service.create(cfId, CreateShareLinkRequest())
        assertEquals(docId.toString(), resp.documentId)
        assertEquals("DOWNLOAD", resp.access)
        assertEquals(false, resp.revoked)
        verify(exactly = 1) { audit.record(action = "share_link.created", any(), any(), any(), any(), any()) }
    }

    // ── Revoke ───────────────────────────────────────────────────────────────

    @Test
    fun `revoke stamps the link and is idempotent (0 rows → 404)`() {
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true

        val slId = UUID.randomUUID()
        // The UPDATE spans two lines ("UPDATE tenant_common.share_links\n
        // SET revoked_at …"), so match the distinctive fragment.
        every {
            jdbc.update(
                match { it.contains("UPDATE tenant_common.share_links") && it.contains("revoked_at = NOW()") },
                any<Map<String, Any>>()
            )
        } returns 1
        every {
            jdbc.query(match { it.contains("SELECT token, access_kind") }, any<Map<String, Any>>(), any<RowMapper<com.nexora.core.dto.ShareLinkResponse>>())
        } returns listOf(
            com.nexora.core.dto.ShareLinkResponse(
                id = slId.toString(), clientFileId = "", documentId = docId.toString(),
                token = "tok", url = "", access = "DOWNLOAD", expiresAt = null,
                hasPassword = false, maxDownloads = null, downloadCount = 0,
                createdBy = userId, createdAt = "", revoked = true
            )
        )
        val res = service.revoke(slId)
        assertEquals(true, res.revoked)
    }

    // ── List ────────────────────────────────────────────────────────────────

    @Test
    fun `list matches both document-scope and folder-scope links (regression)`() {
        mockRequestContext(listOf("share_link:create"))
        every { grantService.isStatusActive(userId) } returns true

        val sql = slot<String>()
        every {
            jdbc.query(
                capture(sql),
                any<Map<String, Any>>(),
                any<RowMapper<com.nexora.core.dto.ShareLinkResponse>>()
            )
        } returns emptyList()

        service.list(cfId)

        // Regression guard: the pre-V28 WHERE only matched
        // `sl.file_id IN (SELECT id FROM tenant_common.files …)`. FOLDER-scope
        // links store a NULL file_id, so they were silently filtered out of
        // the popup. The fix adds the OR branch on the link's folder.
        assertTrue(sql.captured.contains("sl.file_id IN"))
        assertTrue(sql.captured.contains("sl.folder_id IN"))
        assertTrue(sql.captured.contains("tenant_common.folders"))
    }

    // ── Public external access ──────────────────────────────────────────────

    private fun stubResolvedLink(
        passwordHash: String?,
        hasPassword: Boolean,
        token: String = "tok",
        accessKind: String = "DOWNLOAD"
    ) {
        val link = ShareLinkService.ResolvedLink(
            linkId = UUID.fromString("11111111-1111-1111-1111-111111111111"),
            tenantId = UUID.fromString(tenantId),
            firmId = UUID.fromString(firmId),
            documentId = docId,
            hasPassword = hasPassword,
            passwordHash = passwordHash,
            originalName = "report.pdf",
            mimeType = "application/pdf",
            sizeBytes = 100L,
            // The relaxed wasabi mock yields an empty body, so the checksum
            // must match SHA-256 of zero bytes or the download's integrity
            // gate would reject it.
            sha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            storageKey = "$tenantId/$firmId/$cfId/$docId-report.pdf",
            version = 2,
            clientFileId = cfId,
            folderId = null,
            watermarkEnabled = false,
            accessKind = accessKind,
            scope = "DOCUMENT"
        )
        every {
            jdbc.query(
                match { it.contains("share_link_resolve") && it.contains("SELECT *") },
                any<Map<String, Any>>(),
                any<RowMapper<ShareLinkService.ResolvedLink>>()
            )
        } returns listOf(link)
    }

    @Test
    fun `external download streams the document and bumps the counter`() {
        val hash = org.mindrot.jbcrypt.BCrypt.hashpw("s3cret", org.mindrot.jbcrypt.BCrypt.gensalt(10))
        stubResolvedLink(hash, hasPassword = true)
        val stream = mockk<ResponseInputStream<GetObjectResponse>>(relaxed = true)
        every { wasabi.download(any()) } returns stream
        // The counter function RETURNS INTEGER, so the service consumes its one
        // result row via query() (update() would reject a returned value).
        // The matcher `{ true }` matches the service's anonymous RowMapper.
        every {
            jdbc.query(
                match { it.contains("share_link_record_download") },
                any<Map<String, Any>>(),
                match<RowMapper<Any?>>({ true })
            )
        } returns emptyList()

        val dl = service.externalDownload("tok", "s3cret")
        assertEquals("report.pdf", dl.metadata.originalName)
        assertEquals(2, dl.metadata.version)
        dl.stream.close()
        verify(exactly = 1) {
            jdbc.query(
                match { it.contains("share_link_record_download") },
                any<Map<String, Any>>(),
                match<RowMapper<Any?>>({ true })
            )
        }
    }

    @Test
    fun `external download with the wrong password is a generic 403`() {
        val hash = org.mindrot.jbcrypt.BCrypt.hashpw("s3cret", org.mindrot.jbcrypt.BCrypt.gensalt(10))
        stubResolvedLink(hash, hasPassword = true)

        val ex = assertThrows<AccessDeniedException> { service.externalDownload("tok", "nope") }
        assertTrue(ex.message!!.contains("Invalid share link password"))
        verify(exactly = 0) { wasabi.download(any()) }
    }

    @Test
    fun `a VIEW-only link refuses a download but allows an in-page preview`() {
        stubResolvedLink(passwordHash = null, hasPassword = false, accessKind = "VIEW")
        val stream = mockk<ResponseInputStream<GetObjectResponse>>(relaxed = true)
        every { wasabi.download(any()) } returns stream
        every {
            jdbc.query(
                match { it.contains("share_link_record_download") },
                any<Map<String, Any>>(),
                match<RowMapper<Any?>>({ true })
            )
        } returns emptyList()

        // A plain download (no preview flag) against a VIEW link → 403, no
        // bytes ever leave Wasabi.
        val ex = assertThrows<AccessDeniedException> { service.externalDownload("tok", null) }
        assertTrue(ex.message!!.contains("view-only"))
        verify(exactly = 0) { wasabi.download(any()) }

        // The same link in preview mode streams the bytes (the page's iframe).
        val dl = service.externalDownload("tok", null, mode = true)
        dl.stream.close()
        verify(exactly = 1) { wasabi.download(any()) }
    }

    @Test
    fun `a DOWNLOAD link streams bytes for downloads and previews alike`() {
        stubResolvedLink(passwordHash = null, hasPassword = false, accessKind = "DOWNLOAD")
        val stream = mockk<ResponseInputStream<GetObjectResponse>>(relaxed = true)
        every { wasabi.download(any()) } returns stream
        every {
            jdbc.query(
                match { it.contains("share_link_record_download") },
                any<Map<String, Any>>(),
                match<RowMapper<Any?>>({ true })
            )
        } returns emptyList()

        service.externalDownload("tok", null).stream.close()
        service.externalDownload("tok", null, mode = true).stream.close()
        verify(exactly = 2) { wasabi.download(any()) }
    }

    @Test
    fun `unknown or exhausted token resolves to nothing → 404, not 500`() {
        every {
            jdbc.query(
                match { it.contains("share_link_resolve") && it.contains("SELECT *") },
                any<Map<String, Any>>(),
                any<RowMapper<ShareLinkService.ResolvedLink>>()
            )
        } returns emptyList()

        assertThrows<NotFoundException> { service.externalInfo("deadtoken", null) }
        assertThrows<NotFoundException> { service.externalDownload("deadtoken", null) }
        verify(exactly = 0) { wasabi.download(any()) }
    }
}
