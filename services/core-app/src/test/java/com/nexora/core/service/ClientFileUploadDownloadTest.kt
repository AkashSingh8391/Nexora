package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.exception.AccessDeniedException
import com.nexora.core.exception.ConflictException
import com.nexora.core.exception.NotFoundException
import com.nexora.core.exception.PayloadTooLargeException
import com.nexora.core.storage.WasabiStorageService
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.servlet.autoconfigure.MultipartProperties
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.util.unit.DataSize
import org.springframework.web.context.request.RequestContextHolder
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sprint 3: document upload/download over Wasabi.
 *
 * Covers the dev + audit matrix:
 *  - happy path: size gate → SHA-256 → Wasabi PUT (tenant-scoped key) →
 *    files + file_versions insert in its own tx → audit seal
 *  - 413 per-file cap (service layer, before any storage write)
 *  - object-level / capability / status denials (403, no side effects)
 *  - compensation: metadata insert fails → orphan storage object deleted
 *  - download: role + object authz, latest-document select, audit seal,
 *    no-document → 404 (not 500)
 */
class ClientFileUploadDownloadTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val grantService: ClientFileGrantService = mockk()
    private val evidence: EvidenceExportService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)
    // The service builds its own TransactionTemplate(txManager) internally; a
    // relaxed manager lets execute{...} run the block synchronously and let
    // getTransaction/commit/rollback no-op (relaxed).
    private val txManager: PlatformTransactionManager = mockk(relaxed = true)

    private val multipartProperties = MultipartProperties().apply {
        maxFileSize = DataSize.ofBytes(1024L)
        maxRequestSize = DataSize.ofBytes(2048L)
    }

    private val outboxStore: com.nexora.core.email.OutboxEventStore = mockk(relaxed = true)
    private val service =
        ClientFileService(jdbc, grantService, evidence, wasabi, audit, txManager, multipartProperties, outboxStore)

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

    private fun stubActiveGrants() {
        every { grantService.isStatusActive(userId) } returns true
        every { grantService.hasAccess(userId, fileId, "write") } returns true
        every { grantService.hasAccess(userId, fileId, "download") } returns true
        // BUG-1 ownership guard: the target client file resolves in this
        // caller's own tenant + firm (the row resolveClientFile SELECTs).
        stubOwnedClientFile()
    }

    /** The upload's tenant+firm-qualified ownership check on the client file. */
    private fun stubOwnedClientFile() {
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") && it.contains("firm_id = :fid") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString(fileId))
    }

    /** The client file is NOT visible in the caller's tenant + firm
     *  (a foreign/unknown id) → the ownership guard rejects the upload. */
    private fun stubForeignClientFile() {
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") && it.contains("firm_id = :fid") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns emptyList()
    }

    private fun file(bytes: Long): MockMultipartFile {
        // The upload gate requires the bytes to carry the %PDF signature
        // (magic-byte check), so build a body that starts with it.
        val head = "%PDF-1.7 ".toByteArray()
        val body = ByteArray(bytes.toInt()) { 1 }
        for (i in head.indices) body[i] = head[i]
        return MockMultipartFile("file", "report.pdf", "application/pdf", body)
    }

    // ── Upload happy path ─────────────────────────────────────────────────────

    @Test
    fun `upload stores the object with a tenant-scoped key and inserts both rows`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val keySlot = slot<String>()
        val filesParams = slot<Map<String, Any>>()
        val versionsParams = slot<Map<String, Any>>()
        every { wasabi.upload(capture(keySlot), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, capture(versionsParams)) } returns 1

        val resp = service.upload(UUID.fromString(fileId), file(512L))

        assertEquals(fileId, resp.clientFileId)
        assertEquals("wasabi", resp.storageBackend)
        assertEquals(1, resp.version)
        assertEquals(512L, resp.sizeBytes)
        assertEquals(64, resp.sha256.length)
        // storage key is tenant + firm + client-file scoped: a caller from
        // another tenant can never collide with or read this key.
        assertTrue(
            keySlot.captured.startsWith("$tenantId/$firmId/$fileId/"),
            "expected tenant-scoped key, got ${keySlot.captured}"
        )
        assertEquals(UUID.fromString(fileId), filesParams.captured["cfid"])
        assertEquals(filesParams.captured["sha"], resp.sha256)
        assertEquals(versionsParams.captured["sha"], resp.sha256)

        verify(exactly = 1) { audit.record(action = "document.uploaded", any(), any(), any(), any(), any()) }
    }

    // ── 413 ────────────────────────────────────────────────────────────────────

    @Test
    fun `oversized upload is rejected with PayloadTooLargeException before any storage write`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val ex = assertThrows<PayloadTooLargeException> {
            service.upload(UUID.fromString(fileId), file(4096L))
        }
        assertTrue(ex.message!!.contains("maximum allowed size"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    @Test
    fun `an empty upload is rejected before any storage write`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val empty = MockMultipartFile("file", "blank.pdf", "application/pdf", ByteArray(0))
        val ex = assertThrows<IllegalArgumentException> {
            service.upload(UUID.fromString(fileId), empty)
        }
        assertTrue(ex.message!!.contains("empty"))
        // Nothing reached Wasabi and no metadata/capture row was created.
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) }
    }

    // ── File-type gate (extension / MIME / magic bytes) ─────────────────────

    @Test
    fun `an unsupported extension is rejected before any storage write or DB insert`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val html = MockMultipartFile("file", "page.html", "text/html", "<!DOCTYPE html><script>1</script>".toByteArray())
        val ex = assertThrows<IllegalArgumentException> {
            service.upload(UUID.fromString(fileId), html)
        }
        assertTrue(ex.message!!.contains("Unsupported file type '.html'"))
        // Nothing reached Wasabi and no metadata row was created.
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `a pdf whose bytes are not a pdf is rejected on the magic-byte signature`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        // extension + declared MIME are both ".pdf"/"application/pdf" but the
        // real bytes are an HTML page — the stored-XSS vector the signature
        // check exists to stop.
        val mislabeled = MockMultipartFile("file", "report.pdf", "application/pdf", "<!DOCTYPE html><html></html>".toByteArray())
        val ex = assertThrows<IllegalArgumentException> {
            service.upload(UUID.fromString(fileId), mislabeled)
        }
        assertTrue(ex.message!!.contains("does not match a .pdf signature"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `a pdf declared with a wrong MIME type is rejected before storage`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val body = "%PDF-1.7 body".toByteArray()
        val wrongMime = MockMultipartFile("file", "report.pdf", "text/html", body)
        val ex = assertThrows<IllegalArgumentException> {
            service.upload(UUID.fromString(fileId), wrongMime)
        }
        assertTrue(ex.message!!.contains("not allowed for a .pdf file"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    // ── Media uploads (video / audio) — same gate, same happy path ─────────

    /** ISO-BMFF head: 4-byte box size + "ftyp" box type. */
    private fun mp4Body(sizeBytes: Int): ByteArray {
        val b = ByteArray(sizeBytes) { 1 }
        byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
            .forEachIndexed { i, v -> b[i] = v.toByte() }
        return b
    }

    @Test
    fun `an MP4 video uploads with the real MIME and is stored tenant-scoped`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val keySlot = slot<String>()
        val filesParams = slot<Map<String, Any>>()
        every { wasabi.upload(capture(keySlot), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        val clip = MockMultipartFile("file", "site-tour.mp4", "video/mp4", mp4Body(256))
        val resp = service.upload(UUID.fromString(fileId), clip)

        assertEquals("video/mp4", filesParams.captured["mime"] as String)
        assertEquals(256L, resp.sizeBytes)
        assertEquals("site-tour.mp4", resp.originalName)
        assertTrue(keySlot.captured.startsWith("$tenantId/$firmId/$fileId/"))
        verify(exactly = 1) { audit.record(action = "document.uploaded", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an MP3 audio file uploads via the ID3 tag signature`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val filesParams = slot<Map<String, Any>>()
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        val track = MockMultipartFile(
            "file", "meeting.mp3", "audio/mpeg",
            byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 1, 2, 3)
        )
        val resp = service.upload(UUID.fromString(fileId), track)

        assertEquals("audio/mpeg", filesParams.captured["mime"] as String)
        assertEquals(9L, resp.sizeBytes)
    }

    @Test
    fun `an MP4 whose bytes are not an MP4 is rejected on the ftyp signature`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val mislabeled = MockMultipartFile("file", "clip.mp4", "video/mp4", "<html>x</html>".toByteArray())
        val ex = assertThrows<IllegalArgumentException> {
            service.upload(UUID.fromString(fileId), mislabeled)
        }
        assertTrue(ex.message!!.contains("does not match a .mp4 signature"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `an unlisted media extension (avi) is rejected before any storage write`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val avi = MockMultipartFile("file", "movie.avi", "video/x-msvideo", byteArrayOf(1, 2, 3))
        val ex = assertThrows<IllegalArgumentException> {
            service.upload(UUID.fromString(fileId), avi)
        }
        assertTrue(ex.message!!.contains("Unsupported file type '.avi'"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    // ── Folder targeting: the upload lands in EXACTLY the selected folder ──

    private fun pdfFile(name: String = "report.pdf"): MockMultipartFile =
        MockMultipartFile("file", name, "application/pdf", "%PDF-1.7 body".toByteArray())

    @Test
    fun `upload into the root (no folder) stores the row with a null folder_id`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val filesParams = slot<Map<String, Any>>()
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        service.upload(UUID.fromString(fileId), pdfFile())

        assertEquals(null, filesParams.captured["folderId"])
        // root-scoped auto-versioning lookup: only root documents compete.
        verify(exactly = 1) {
            jdbc.query(
                match { it.contains("SELECT id, version, sha256 FROM tenant_common.files") && it.contains("folder_id IS NULL") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        }
    }

    @Test
    fun `upload into a folder stores the row with that exact folder_id`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val parent = UUID.randomUUID()
        val nested = UUID.randomUUID()
        // The folder validation echoes back the requested :fid, so each
        // upload is validated against the exact folder it asked for.
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } answers {
            // Echo the requested :fid back — validation passes only for a
            // real folder of this client file, per upload.
            listOf(arg<Map<String, Any>>(1)["fid"] as UUID)
        }
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }

        val nestedParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(nestedParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        service.upload(UUID.fromString(fileId), pdfFile(), nested)
        // the SELECTED nested folder — not an ancestor, not a deeper child.
        assertEquals(nested, nestedParams.captured["folderId"])

        val parentParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(parentParams)) } returns 1
        service.upload(UUID.fromString(fileId), pdfFile(), parent)
        // a parent upload targets the parent, not the nested child.
        assertEquals(parent, parentParams.captured["folderId"])
    }

    @Test
    fun `re-upload of the same name into a DIFFERENT folder creates a new document there`() {
        // The "deepest subfolder" defect: a same-named doc already exists in
        // a deep folder; uploading that name into another folder must NOT
        // version-bump the deep doc — it creates a fresh document in the
        // selected folder. The folder-scoped lookup returns no match.
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val targetFolder = UUID.randomUUID()
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(targetFolder)
        // No same-name document in THIS folder (the deep one is out of scope
        // for the lookup) → the INSERT branch runs.
        every {
            jdbc.query(
                match {
                    it.contains("SELECT id, version, sha256 FROM tenant_common.files") &&
                        it.contains("folder_id = :fid")
                },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        } returns emptyList()
        val filesParams = slot<Map<String, Any>>()
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile(), targetFolder)

        assertEquals(1, resp.version, "must be a NEW document, not a version bump of the deep doc")
        assertEquals(targetFolder, filesParams.captured["folderId"])
        // The deep document is untouched: no UPDATE of any other row's version.
        verify(exactly = 0) { jdbc.update(match { it.contains("SET version = :v") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `re-upload of the same name into the SAME folder version-bumps that document`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val targetFolder = UUID.randomUUID()
        val deepDocId = UUID.randomUUID()
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(targetFolder)
        // A same-name document DOES exist in this folder → version bump.
        every {
            jdbc.query(
                match {
                    it.contains("SELECT id, version, sha256 FROM tenant_common.files") &&
                        it.contains("folder_id = :fid")
                },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        } returns listOf(Triple(deepDocId, 2, "$tenantId/$firmId/$fileId/$deepDocId-v2.pdf"))
        val updateParams = slot<Map<String, Any>>()
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("SET version = :v, storage_key = :key") }, capture(updateParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile(), targetFolder)

        assertEquals(3, resp.version)
        assertEquals(deepDocId, updateParams.captured["id"])
    }

    // ── Firm-wide content de-dup (QA): different filename, identical bytes ──
    //
    // The upload path computes the content SHA-256 and consults the firm-wide
    // content gate (SELECT COUNT(1) … sha256 = …) BEFORE any storage write.
    // A different filename whose bytes already exist anywhere in the firm is
    // refused → no new document / version, no Wasabi PUT, no DB insert. This
    // is the interactive-lane counterpart of the bulk import's
    // CONTENT_ALREADY_CAPTURED skip.

    @Test
    fun `different filename with identical content is refused before any storage write`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()
        // A different name → the same-name lookup finds nothing (relaxed), so
        // only the firm-wide content gate can fire.
        every {
            jdbc.query(
                match { it.contains("SELECT COUNT(1) FROM tenant_common.files") },
                any<Map<String, Any>>(),
                any<RowMapper<Boolean>>()
            )
        } returns listOf(true)

        val ex = assertThrows<ConflictException> {
            service.upload(UUID.fromString(fileId), pdfFile("a-brand-new-name.pdf"))
        }
        assertTrue(ex.message!!.contains("Duplicate file detected"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `different filename with NEW content (no firm-wide match) still uploads`() {
        // The content gate finds no match → the upload proceeds and creates a
        // fresh version-1 document, proving versioning is not regressed.
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()
        every {
            jdbc.query(
                match { it.contains("SELECT COUNT(1) FROM tenant_common.files") },
                any<Map<String, Any>>(),
                any<RowMapper<Boolean>>()
            )
        } returns listOf(false)
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile("unique-content.pdf"))
        assertEquals(1, resp.version)
        verify(exactly = 1) { wasabi.upload(any(), any(), any(), any()) }
    }

    // ── BUG-1 ownership regression (cross-firm / cross-tenant upload) ──────
    //
    // The upload guard resolves the target client file in the CALLER's own
    // tenant + firm (resolveClientFile). A "*" wildcard caller bypasses the
    // object-grant check, so without the guard a firm/tenant B admin could
    // write a document row stamped with B's tenant/firm onto tenant A's
    // client-file id. These tests model that: the ownership SELECT returns
    // no row for the (foreign) id → 403, and nothing touches storage/DB.

    @Test
    fun `same-firm client file upload succeeds (ownership resolves in caller tenant+firm)`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants() // includes the owned-client-file stub
        every { wasabi.upload(any(), any(), any<Long>(), any()) } answers { firstArg() }
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), file(64L))

        assertEquals(1, resp.version)
        verify(exactly = 1) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    @Test
    fun `cross-firm client file upload is rejected before any storage write`() {
        withContext()
        mockRequestContext(listOf("*"))
        // Caller holds the wildcard (grant bypass) and the account is active,
        // but the client file belongs to ANOTHER FIRM in the same tenant →
        // the ownership guard finds no row.
        every { grantService.isStatusActive(userId) } returns true
        stubForeignClientFile()

        val ex = assertThrows<AccessDeniedException> {
            service.upload(UUID.fromString(fileId), file(64L))
        }
        assertTrue(ex.message!!.contains("Client file not found"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `cross-tenant client file upload is rejected before any storage write`() {
        withContext()
        mockRequestContext(listOf("*"))
        // Same mechanism, different tenant: the foreign client-file id is not
        // resolvable under the caller's tenant_id → guard rejects it.
        every { grantService.isStatusActive(userId) } returns true
        stubForeignClientFile()

        val ex = assertThrows<AccessDeniedException> {
            service.upload(UUID.fromString(fileId), file(64L))
        }
        assertTrue(ex.message!!.contains("Client file not found"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `the upload ownership guard is scoped to the callers own tenant and firm`() {
        // The guard's SELECT must be bound with the CALLER's tenant + firm ids
        // (from TenantContext, i.e. the verified JWT) — that is what makes a
        // foreign file id unresolvable. Capture the bound params and assert.
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        val probe = mutableListOf<Map<String, Any>>()
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") && it.contains("firm_id = :fid") },
                capture(probe),
                any<RowMapper<UUID>>()
            )
        } returns emptyList()

        assertThrows<AccessDeniedException> { service.upload(UUID.fromString(fileId), file(64L)) }

        val params = probe.single()
        assertEquals(UUID.fromString(tenantId), params["tid"], "guard must look the file up under the caller's tenant")
        assertEquals(UUID.fromString(firmId), params["fid"], "guard must look the file up under the caller's firm")
        assertEquals(UUID.fromString(fileId), params["id"])
    }

    @Test
    fun `upload to a client file the caller has no grant on is rejected`() {
        // Unauthorized object access: the caller HAS the write capability
        // (so requirePermission passes) but holds no write grant on this
        // file → requireFileAccess denies (403) before anything runs.
        withContext()
        mockRequestContext(listOf("client_file:write"))
        every { grantService.isStatusActive(userId) } returns true
        every { grantService.hasAccess(userId, fileId, "write") } returns false

        val ex = assertThrows<AccessDeniedException> {
            service.upload(UUID.fromString(fileId), file(64L))
        }
        assertTrue(ex.message!!.contains("write access"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    // ── Authorization ─────────────────────────────────────────────────────────

    @Test
    fun `upload without the write capability is denied with 403`() {
        withContext()
        mockRequestContext(listOf("client_file:read"))
        every { grantService.isStatusActive(userId) } returns true

        val ex = assertThrows<AccessDeniedException> {
            service.upload(UUID.fromString(fileId), file(64L))
        }
        assertTrue(ex.message!!.contains("Missing permission"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    @Test
    fun `deactivated account cannot upload even with a wildcard`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns false

        assertThrows<AccessDeniedException> {
            service.upload(UUID.fromString(fileId), file(64L))
        }
        verify(exactly = 0) { wasabi.upload(any(), any(), any<Long>(), any()) }
    }

    // ── Compensation ───────────────────────────────────────────────────────────

    @Test
    fun `metadata insert failure deletes the orphaned storage object`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()

        val putKey = slot<String>()
        val delKey = slot<String>()
        every { wasabi.upload(capture(putKey), any(), any<Long>(), any()) } answers { firstArg() }
        every {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>())
        } throws RuntimeException("db down")
        justRun { wasabi.delete(capture(delKey)) }

        val ex = assertThrows<RuntimeException> {
            service.upload(UUID.fromString(fileId), file(64L))
        }
        assertEquals("db down", ex.message)
        // The compensated delete must target the very key that was PUT.
        assertEquals(putKey.captured, delKey.captured)
        verify(exactly = 1) { wasabi.delete(putKey.captured) }
    }

    // ── Download ───────────────────────────────────────────────────────────────

    @Test
    fun `download streams the latest document and seals the event`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()
        // relaxed: close() returns Unit; the stream body is never read here.
        val stream = mockk<ResponseInputStream<GetObjectResponse>>(relaxed = true)
        every { wasabi.download(any()) } returns stream
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.original_name") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(
            mapOf(
                "documentId" to "eeeeeeee-0000-0000-0000-000000000001",
                "originalName" to "report.pdf",
                "mimeType" to "application/pdf",
                "sizeBytes" to 3L,
                "storageKey" to "$tenantId/$firmId/$fileId/doc-report.pdf",
                "version" to 2
            )
        )

        val dl = service.downloadDocument(UUID.fromString(fileId))
        assertEquals("report.pdf", dl.originalName)
        assertEquals(2, dl.version)
        dl.close()
        verify(exactly = 1) { audit.record(action = "document.downloaded", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `download with no uploaded document is a 404, not a 500`() {
        withContext()
        mockRequestContext(listOf("*"))
        stubActiveGrants()
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.original_name") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns emptyList()

        assertThrows<NotFoundException> {
            service.downloadDocument(UUID.fromString(fileId))
        }
        verify(exactly = 0) { wasabi.download(any()) }
    }

    @Test
    fun `download without the download permission is denied`() {
        withContext()
        mockRequestContext(listOf("client_file:read"))
        every { grantService.isStatusActive(userId) } returns true

        val ex = assertThrows<AccessDeniedException> {
            service.downloadDocument(UUID.fromString(fileId))
        }
        assertTrue(ex.message!!.contains("Missing permission: client_file:download"))
    }
}
