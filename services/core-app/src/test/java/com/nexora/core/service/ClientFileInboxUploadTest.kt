package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.exception.AccessDeniedException
import com.nexora.core.exception.ConflictException
import com.nexora.core.exception.NotFoundException
import com.nexora.core.exception.PayloadTooLargeException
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
import org.springframework.boot.servlet.autoconfigure.MultipartProperties
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.util.unit.DataSize
import org.springframework.web.context.request.RequestContextHolder
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 1 / MVP PRD §6.7 Mode A: GENERAL INBOX TRAY upload.
 *
 * `ClientFileService.uploadInbox` must:
 *  - run the SAME pre-storage chain as the client-file upload (role check,
 *    active-account check, size gate, SHA-256, magic-byte gate, storage-first
 *    with compensation) — with NO client file anywhere;
 *  - write a `files` row with `client_file_id = NULL` and a
 *    `tenant/firm/inbox/...` storage key;
 *  - register the capture with `upload_source = 'inbox'`, a NULL client
 *    file / client id, and OMIT `clientFileId` from the DOCUMENT_CAPTURED
 *    outbox payload (the capture pipeline then runs client matching);
 *  - never create a fake client or client file (no `client_files` lookup
 *    or insert on this path).
 *
 * Pure MockK (no DB) — mirrors DocumentCaptureTest's bootstrap.
 */
class ClientFileInboxUploadTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val grantService: ClientFileGrantService = mockk()
    private val evidence: EvidenceExportService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val txManager: PlatformTransactionManager = mockk(relaxed = true)
    private val outboxStore: com.nexora.core.email.OutboxEventStore = mockk(relaxed = true)

    private val multipartProperties = MultipartProperties().apply {
        maxFileSize = DataSize.ofBytes(1024L)
        maxRequestSize = DataSize.ofBytes(2048L)
    }

    private val service =
        ClientFileService(jdbc, grantService, evidence, wasabi, audit, txManager, multipartProperties, outboxStore)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"

    private val pdfBody = "%PDF-1.7 inbox-body".toByteArray()

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenantId, firmId)
        mockRequestContext(listOf("client_file:write"))
        every { grantService.isStatusActive(userId) } returns true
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

    private fun pdf(name: String = "report.pdf", bytes: Int = 512): MockMultipartFile {
        val body = ByteArray(bytes) { 1 }
        System.arraycopy("%PDF-1.7 ".toByteArray(), 0, body, 0, 8)
        return MockMultipartFile("file", name, "application/pdf", body)
    }

    /** No same-name INBOX document → the fresh-insert branch (v1). */
    private fun stubNoInboxDocument() {
        every {
            jdbc.query(
                match {
                    it.contains("SELECT id, version, sha256 FROM tenant_common.files") &&
                        it.contains("client_file_id IS NULL AND tenant_id = :tid AND firm_id = :fid")
                },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        } returns emptyList()
    }

    /** The capture step's "does the document record exist" check. */
    private fun stubRecordExists(exists: Boolean = true) {
        every {
            jdbc.query(
                match { it.contains("SELECT 1 FROM tenant_common.files") },
                any<Map<String, Any>>(),
                any<RowMapper<Int>>()
            )
        } returns if (exists) listOf(1) else emptyList()
    }

    // ── Happy path ─────────────────────────────────────────────────────────

    @Test
    fun `inbox upload writes a client-less files row under a tenant+firm+inbox storage key`() {
        stubNoInboxDocument()
        stubRecordExists(true)
        every { wasabi.exists(any()) } returns true
        val filesParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        val keySlot = slot<String>()
        every { wasabi.upload(capture(keySlot), any(), any<Long>(), any()) } answers { firstArg() }

        val resp = service.uploadInbox(pdf())

        assertEquals(null, resp.clientFileId, "inbox uploads carry no client file")
        assertEquals(1, resp.version)
        assertEquals("wasabi", resp.storageBackend)
        assertEquals(64, resp.sha256.length)
        // tenant + firm scoped key under the "inbox" segment — no client
        // file id anywhere in the path.
        assertTrue(
            keySlot.captured.startsWith("$tenantId/$firmId/inbox/"),
            "expected tenant/firm/inbox storage key, got ${keySlot.captured}"
        )
        assertEquals(null, filesParams.captured["cfid"], "files.client_file_id is NULL for inbox")
        assertEquals(null, filesParams.captured["folderId"], "no folder on the general tray")
        assertEquals(UUID.fromString(firmId), filesParams.captured["fid"], "firm id from the JWT context")
    }

    // ── Firm-wide content de-dup (QA): different filename, identical bytes ──
    // The general-inbox lane consults the same firm-wide content gate
    // (SELECT COUNT(1) … sha256 = …) before any storage write; a different
    // name whose content already exists in the firm is refused.

    @Test
    fun `inbox upload of a different filename with identical content is refused before storage`() {
        stubNoInboxDocument()
        every {
            jdbc.query(
                match { it.contains("SELECT COUNT(1) FROM tenant_common.files") },
                any<Map<String, Any>>(),
                any<RowMapper<Boolean>>()
            )
        } returns listOf(true)

        val ex = assertThrows<ConflictException> { service.uploadInbox(pdf("a-brand-new-name.pdf")) }
        assertTrue(ex.message!!.contains("Duplicate file detected"))
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `inbox capture registers with null client file and upload source inbox`() {
        stubNoInboxDocument()
        stubRecordExists(true)
        every { wasabi.exists(any()) } returns true
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        val capParams = slot<Map<String, Any>>()
        every {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, capture(capParams))
        } returns 1

        val resp = service.uploadInbox(pdf())

        assertEquals("CAPTURED", resp.captureStatus)
        val p = capParams.captured
        assertEquals("", p["cfid"], "client_file_id bound as text '' → NULL in the CASE idiom")
        assertEquals("", p["cid"], "no client id is denormalised for the inbox")
        // The 'inbox' upload_source literal is folded into the SQL at
        // construction time (the same place DocumentCaptureTest asserts
        // 'client_file_upload' for the client-file path).
        verify(exactly = 1) {
            jdbc.update(
                match { it.contains("INSERT INTO tenant_common.document_captures") && it.contains("'inbox'") },
                any<Map<String, Any>>()
            )
        }
        // No client-file ownership lookup and no client-id denormalisation
        // happened — the inbox never touches client_files.
        verify(exactly = 0) {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        }
        verify(exactly = 0) {
            jdbc.query(
                match { it.contains("SELECT client_id FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        }
    }

    @Test
    fun `the inbox capture event omits clientFileId from the outbox payload`() {
        stubNoInboxDocument()
        stubRecordExists(true)
        every { wasabi.exists(any()) } returns true
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>()) } returns 1

        service.uploadInbox(pdf())

        val payload = slot<Map<String, Any?>>()
        verify(exactly = 1) {
            outboxStore.insertDocumentCaptured(
                UUID.fromString(tenantId), any(), capture(payload)
            )
        }
        val p = payload.captured
        assertTrue("clientFileId" !in p, "clientFileId must be OMITTED (absent key), not null")
        assertEquals("DOCUMENT_CAPTURED", p["eventType"])
        assertEquals(tenantId, p["tenantId"])
        assertEquals(firmId, p["firmId"])
        assertTrue((p["storageKey"] as String).startsWith("$tenantId/$firmId/inbox/"), "inbox storage key")
        assertEquals(64, (p["sha256"] as String).length)
        assertTrue(p["fileSize"] is Long)
    }

    @Test
    fun `a client-file upload's capture event still carries clientFileId (regression)`() {
        // Mirrors DocumentCaptureTest's happy path; the shared
        // enqueueCapturedEvent change must not drop the field on the
        // Mode-B path. Wildcard perms bypass the object-grant check (a
        // strict-mock grantService would otherwise require a hasAccess stub).
        mockRequestContext(listOf("*"))
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") && it.contains("firm_id = :fid") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd"))
        every {
            jdbc.query(
                match { it.contains("SELECT client_id FROM tenant_common.client_files") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString("550e8400-e29b-41d4-a716-446655440000"))
        every {
            jdbc.query(
                match { it.contains("SELECT id, version, sha256 FROM tenant_common.files") && it.contains("folder_id IS NULL") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        } returns emptyList()
        stubRecordExists(true)
        every { wasabi.exists(any()) } returns true
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd"), pdf())

        assertEquals("dddddddd-dddd-dddd-dddd-dddddddddddd", resp.clientFileId, "client-file upload keeps its client file")
        val payload = slot<Map<String, Any?>>()
        verify(exactly = 1) {
            outboxStore.insertDocumentCaptured(any(), any(), capture(payload))
        }
        assertEquals("dddddddd-dddd-dddd-dddd-dddddddddddd", payload.captured["clientFileId"], "field present on Mode B")
    }

    // ── Rejections (pre-storage) ──────────────────────────────────────────

    @Test
    fun `empty file is rejected before any storage write`() {
        stubNoInboxDocument()
        val empty = MockMultipartFile("file", "empty.pdf", "application/pdf", ByteArray(0))
        assertThrows<IllegalArgumentException> { service.uploadInbox(empty) }
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
        verify(exactly = 0) { jdbc.update(any(), any<Map<String, Any>>()) }
    }

    @Test
    fun `oversized inbox upload is rejected with the configured cap`() {
        stubNoInboxDocument()
        assertThrows<PayloadTooLargeException> { service.uploadInbox(pdf(bytes = 4096)) }
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
    }

    @Test
    fun `unsupported inbox upload type is rejected before storage`() {
        stubNoInboxDocument()
        // Not a PDF signature → the magic-byte gate rejects it even though
        // the extension is in the allow-list.
        val bogus = MockMultipartFile("file", "evil.pdf", "application/pdf", "<!DOCTYPE html>".toByteArray())
        assertThrows<IllegalArgumentException> { service.uploadInbox(bogus) }
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
    }

    @Test
    fun `deactivated accounts are denied even with the capability`() {
        mockRequestContext(listOf("client_file:write"))
        every { grantService.isStatusActive(userId) } returns false
        assertThrows<AccessDeniedException> { service.uploadInbox(pdf()) }
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
    }

    @Test
    fun `a caller without client_file_write is denied`() {
        mockRequestContext(emptyList())
        assertThrows<AccessDeniedException> { service.uploadInbox(pdf()) }
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
    }

    // ── In-box versioning ──────────────────────────────────────────────────

    @Test
    fun `re-uploading the same inbox name versions the inbox row, not a client document`() {
        val existingDoc = UUID.randomUUID()
        every {
            jdbc.query(
                match {
                    it.contains("SELECT id, version, sha256 FROM tenant_common.files") &&
                        it.contains("client_file_id IS NULL AND tenant_id = :tid AND firm_id = :fid")
                },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        } returns listOf(Triple(existingDoc, 1, "$tenantId/$firmId/inbox/$existingDoc-old"))
        stubRecordExists(true)
        every { wasabi.exists(any()) } returns true
        val versionsParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, capture(versionsParams)) } returns 1
        every { jdbc.update(match { it.contains("UPDATE tenant_common.files") }, any<Map<String, Any>>()) } returns 1

        val resp = service.uploadInbox(pdf())

        assertEquals(2, resp.version, "the inbox re-upload becomes version 2 of the existing inbox document")
        assertEquals(existingDoc.toString(), resp.documentId, "same document row, version bumped")
        assertEquals(existingDoc, versionsParams.captured["fid2"], "version row points at the existing doc")
        // The fresh-document INSERT must NOT have run on the version-bump path.
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    // ── Optional inbox folder (Phase 1 · uploadInbox(file, folderId?)) ─────

    @Test
    fun `an inbox upload into a firm-level inbox folder stores under that folder`() {
        val folderId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd")
        // Firm-level folder lookup (client_file_id IS NULL, same tenant + firm).
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders") && it.contains("client_file_id IS NULL") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(folderId)
        stubNoInboxDocument()
        stubRecordExists(true)
        every { wasabi.exists(any()) } returns true
        val filesParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        val keySlot = slot<String>()
        every { wasabi.upload(capture(keySlot), any(), any<Long>(), any()) } answers { firstArg() }

        val resp = service.uploadInbox(pdf(), folderId)

        assertEquals(null, resp.clientFileId, "still a client-less inbox document")
        assertEquals(folderId, filesParams.captured["folderId"], "files.folder_id = the chosen inbox folder")
        assertTrue(
            keySlot.captured.startsWith("$tenantId/$firmId/inbox/$folderId/"),
            "expected the storage key under the inbox folder, got ${keySlot.captured}"
        )
        // The folder must have been validated as firm-level for the caller's
        // own tenant + firm.
        verify(exactly = 1) {
            jdbc.query(
                match {
                    it.contains("SELECT id FROM tenant_common.folders") &&
                        it.contains("tenant_id = :tid AND firm_id = :fid2")
                },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        }
    }

    @Test
    fun `an inbox upload into a foreign or client-file-scoped folder is rejected before storage`() {
        val foreignFolder = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")
        // No folder row matches → a client-file-scoped folder in this firm, or
        // a folder belonging to another firm/tenant: both must be rejected.
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns emptyList()

        assertThrows<NotFoundException> { service.uploadInbox(pdf(), foreignFolder) }
        verify(exactly = 0) { wasabi.upload(any(), any(), any(), any()) }
        verify(exactly = 0) { jdbc.update(any(), any<Map<String, Any>>()) }
    }
}
