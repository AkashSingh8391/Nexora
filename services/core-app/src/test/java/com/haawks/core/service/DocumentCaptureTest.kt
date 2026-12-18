package com.haawks.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.core.storage.WasabiStorageService
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.servlet.autoconfigure.MultipartProperties
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockMultipartFile
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.util.unit.DataSize
import org.springframework.web.context.request.RequestContextHolder
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sprint 4: document-capture registry tests.
 *
 * Covers the capture step that runs after a successful upload commit:
 *  - happy path: PENDING insert → verify record+object → CAPTURED + a
 *    single `document.captured` event
 *  - the capture row carries the full required detail set (document /
 *    client / firm / tenant ids, filename, storage location, type, size,
 *    upload source + uploader)
 *  - duplicate registration is a no-op: the ON CONFLICT guard and the
 *    `status <> target` UPDATE make a second capture of the same
 *    (document, version) seal no event
 *  - a version-bump re-upload produces a NEW capture for the new version
 *  - record missing OR object missing → FAILED + a single
 *    `document.capture_failed` event, with the upload itself still 201
 *  - a FAILED capture heals to CAPTURED on a later re-capture
 *  - an infrastructure failure in the capture step is swallowed: the
 *    upload reports PENDING and the document row is still created
 *
 * The "new document" branch (no same-name doc) is exercised because it is
 * the common first-upload case; the document id is a freshly generated UUID
 * so tests capture it from the `files` INSERT rather than hard-coding it.
 */
class DocumentCaptureTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val grantService: ClientFileGrantService = mockk()
    private val evidence: EvidenceExportService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val txManager: PlatformTransactionManager = mockk(relaxed = true)
    // P0-1: the outbox half of the DOCUMENT_CAPTURED producer (relaxed: the
    // capture tests assert on the jdbc flip + audit; outbox delivery is
    // covered by OutboxDispatcherTest + the embedded-broker test).
    private val outboxStore: com.haawks.core.email.OutboxEventStore = mockk(relaxed = true)

    private val multipartProperties = MultipartProperties().apply {
        maxFileSize = DataSize.ofMegabytes(25L)
        maxRequestSize = DataSize.ofMegabytes(30L)
    }

    private val service =
        ClientFileService(jdbc, grantService, evidence, wasabi, audit, txManager, multipartProperties, outboxStore)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val fileId = "dddddddd-dddd-dddd-dddd-dddddddddddd"
    private val clientId = "550e8400-e29b-41d4-a716-446655440000"

    private val pdfBody = "%PDF-1.7 body".toByteArray()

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

    private fun pdfFile(name: String = "report.pdf") =
        MockMultipartFile("file", name, "application/pdf", pdfBody)

    /** The client file resolves in this caller's tenant + firm (BUG-1 guard). */
    private fun stubOwnedClientFile() {
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.client_files") && it.contains("firm_id = :fid") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString(fileId))
    }

    /** The capture step's denormalised client-id lookup. */
    private fun stubClientOf() {
        every {
            jdbc.query(
                match {
                    it.contains("SELECT client_id FROM tenant_common.client_files") &&
                        it.contains("WHERE id = :cfid")
                },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(UUID.fromString(clientId))
    }

    /** No same-name document exists → the upload takes the INSERT branch (v1). */
    private fun stubNewDocument() {
        every {
            jdbc.query(
                match {
                    it.contains("SELECT id, version, sha256 FROM tenant_common.files") &&
                        it.contains("folder_id IS NULL")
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

    private fun stubObjectExists(exists: Boolean = true) {
        every { wasabi.exists(any()) } returns exists
    }

    // ── Happy path ─────────────────────────────────────────────────────────

    @Test
    fun `upload registers the capture and seals a single captured event`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        stubRecordExists(true)
        stubObjectExists(true)
        val filesParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 1
        // The PENDING row must exist so the CAPTURED transition matches it.
        every { jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile())
        val documentId = filesParams.captured["id"] as UUID

        assertEquals("CAPTURED", resp.captureStatus)
        // PENDING insert … then exactly one CAPTURED transition …
        verify(exactly = 1) {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>())
        }
        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>())
        }
        // … and P0-1: exactly ONE outbox DOCUMENT_CAPTURED event, enqueued
        // atomically with the transition, carrying the full field set.
        val outboxPayload = slot<Map<String, Any?>>()
        verify(exactly = 1) {
            outboxStore.insertDocumentCaptured(
                UUID.fromString(tenantId), documentId, capture(outboxPayload)
            )
        }
        val p = outboxPayload.captured
        assertTrue(p["eventId"] is String && (p["eventId"] as String).isNotBlank(), "the stable eventId (idempotency key) is enqueued")
        assertEquals("DOCUMENT_CAPTURED", p["eventType"])
        assertEquals(tenantId, p["tenantId"], "tenant id from the server-side context")
        assertEquals(firmId, p["firmId"])
        assertEquals(documentId.toString(), p["documentId"])
        assertEquals(fileId, p["clientFileId"])
        assertTrue((p["storageKey"] as String).startsWith("$tenantId/$firmId/$fileId/"), "tenant-scoped storage key")
        assertEquals(pdfBody.size.toLong(), p["fileSize"])
        assertEquals("application/pdf", p["contentType"])
        assertEquals(64, (p["sha256"] as String).length, "sha256 carried for the post-fetch cross-check")
        // ISO-8601 string: the payload JSONB is serialised without a
        // JavaTimeModule, so the dispatcher's parseInstant() recovers it.
        assertTrue(p["capturedAt"] is String && (p["capturedAt"] as String).contains("T"), "capturedAt enqueued as ISO-8601")
        // … and exactly ONE document.captured event for the new doc (the
        // document.uploaded event is a different action and not counted).
        verify(exactly = 1) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURED,
                any(),
                match { it["document_id"].toString() == documentId.toString() && it["version"] == 1 },
                any(),
                any(),
                match { it == documentId.toString() }
            )
        }
        // No FAILED event on the happy path.
        verify(exactly = 0) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURE_FAILED,
                any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `the capture insert carries the full detail set (params + SQL literals)`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        stubRecordExists(true)
        stubObjectExists(true)
        val filesParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(filesParams)) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>())
        } returns 1

        service.upload(UUID.fromString(fileId), pdfFile())

        val capParams = slot<Map<String, Any>>()
        // One insert, with the literal fields folded into the SQL matcher.
        verify(exactly = 1) {
            jdbc.update(
                match {
                    it.contains("INSERT INTO tenant_common.document_captures") &&
                        it.contains("'client_file_upload'") && // upload source
                        it.contains("'PENDING'") &&            // initial status
                        it.contains("'wasabi'")                 // storage backend
                },
                capture(capParams)
            )
        }
        val p = capParams.captured
        val documentId = filesParams.captured["id"] as UUID
        assertEquals(UUID.fromString(tenantId), p["tid"], "tenant id")
        assertEquals(UUID.fromString(firmId), p["fid"], "firm id")
        assertEquals(documentId, p["did"], "document id (the new doc, not the client file)")
        // client_file_id is bound as TEXT (the V32 NULL-tolerant CASE
        // idiom: '' → NULL), so a non-inbox capture carries the UUID as a
        // string.
        assertEquals(fileId, p["cfid"], "client file id (bound as text)")
        assertEquals(clientId, p["cid"], "client id (denormalised, bound as text)")
        assertEquals(1, p["version"], "version")
        assertEquals("report.pdf", p["name"], "original filename")
        assertEquals("application/pdf", p["mime"], "file type")
        assertEquals(pdfBody.size.toLong(), p["size"], "file size")
        assertEquals(64, (p["sha"] as String).length, "sha256")
        assertTrue((p["key"] as String).startsWith("$tenantId/$firmId/$fileId/"), "tenant-scoped storage key")
        assertEquals(userId, p["by"], "uploaded by (bound as text)")
    }

    // ── Duplicate prevention (requirement 8) ──────────────────────────────

    @Test
    fun `a duplicate capture of the same document+version seals no second event`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        stubRecordExists(true)
        stubObjectExists(true)
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        // The row is already CAPTURED: the ON CONFLICT insert no-ops AND the
        // transition UPDATE (status <> 'CAPTURED') matches zero rows.
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 0
        every { jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>()) } returns 0

        val resp = service.upload(UUID.fromString(fileId), pdfFile())

        assertEquals("CAPTURED", resp.captureStatus)
        // No transition → no event.
        verify(exactly = 0) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURED,
                any(), any(), any(), any(), any()
            )
        }
        // P0-1: no transition ⇒ no outbox row either (duplicate capture
        // never enqueues a second live DOCUMENT_CAPTURED event).
        verify(exactly = 0) {
            outboxStore.insertDocumentCaptured(any(), any(), any())
        }
    }

    @Test
    fun `a version-bump re-upload registers a NEW capture for the new version`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        // A v1 document with the same name already exists in the folder →
        // this upload becomes version 2 of that SAME document row.
        val deepDocId = UUID.randomUUID()
        val deepKey = "$tenantId/$firmId/$fileId/$deepDocId-v1.pdf"
        every {
            jdbc.query(
                match {
                    it.contains("SELECT id, version, sha256 FROM tenant_common.files") &&
                        it.contains("folder_id IS NULL")
                },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, Int, String>>>()
            )
        } returns listOf(Triple(deepDocId, 1, deepKey))
        every {
            jdbc.update(match { it.contains("SET version = :v, storage_key = :key") }, any<Map<String, Any>>())
        } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>()) } returns 1
        stubRecordExists(true)
        stubObjectExists(true)

        val resp = service.upload(UUID.fromString(fileId), pdfFile())

        assertEquals(2, resp.version)
        assertEquals("CAPTURED", resp.captureStatus)
        // The capture row + event are keyed on the NEW version of the doc.
        val updateParams = slot<Map<String, Any>>()
        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, capture(updateParams))
        }
        assertEquals(deepDocId, updateParams.captured["did"])
        assertEquals(2, updateParams.captured["version"])
        verify(exactly = 1) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURED,
                any(),
                match { it["version"] == 2 && it["document_id"].toString() == deepDocId.toString() },
                any(),
                any(),
                match { it == deepDocId.toString() }
            )
        }
    }

    // ── Verification failures → FAILED (upload still succeeds) ─────────────

    @Test
    fun `a missing document record marks the capture FAILED and the upload still succeeds`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        stubRecordExists(false) // the document record vanished
        stubObjectExists(true)
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("SET status = 'FAILED'") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile())

        // Upload succeeded but the capture could not verify the record.
        assertEquals("FAILED", resp.captureStatus)
        val failParams = slot<Map<String, Any>>()
        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET status = 'FAILED'") }, capture(failParams))
        }
        assertTrue(
            failParams.captured["err"].toString().contains("document record missing=false"),
            "last_error must name the missing record"
        )
        verify(exactly = 1) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURE_FAILED,
                any(),
                match { it["record_exists"] == false },
                any(),
                any(),
                any()
            )
        }
        verify(exactly = 0) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURED,
                any(), any(), any(), any(), any()
            )
        }
        // P0-1: a FAILED capture never enqueues a DOCUMENT_CAPTURED event —
        // the event is only ever written atomically with the CAPTURED flip.
        verify(exactly = 0) {
            outboxStore.insertDocumentCaptured(any(), any(), any())
        }
    }

    @Test
    fun `an inaccessible stored object marks the capture FAILED`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        stubRecordExists(true)
        stubObjectExists(false) // Wasabi HEAD says the object is gone
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("SET status = 'FAILED'") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile())

        assertEquals("FAILED", resp.captureStatus)
        val failParams = slot<Map<String, Any>>()
        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET status = 'FAILED'") }, capture(failParams))
        }
        assertTrue(
            failParams.captured["err"].toString().contains("object accessible=false"),
            "last_error must name the inaccessible object"
        )
        verify(exactly = 1) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURE_FAILED,
                any(),
                match { it["object_accessible"] == false },
                any(),
                any(),
                any()
            )
        }
        // P0-1: FAILED (object inaccessible) ⇒ no outbox row (no capture event).
        verify(exactly = 0) {
            outboxStore.insertDocumentCaptured(any(), any(), any())
        }
    }

    @Test
    fun `a FAILED capture heals to CAPTURED on a later re-capture`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        stubRecordExists(true)
        stubObjectExists(true)
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        // The earlier capture left the row FAILED; the transition to
        // CAPTURED matches it (status <> 'CAPTURED') and heals it.
        every { jdbc.update(match { it.contains("SET status = 'CAPTURED'") }, any<Map<String, Any>>()) } returns 1

        val resp = service.upload(UUID.fromString(fileId), pdfFile())

        assertEquals("CAPTURED", resp.captureStatus)
        verify(exactly = 1) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURED,
                any(),
                match { it["object_accessible"] == true },
                any(),
                any(),
                any()
            )
        }
    }

    // ── Fault isolation: capture infra failure never breaks the upload ─────

    @Test
    fun `an infrastructure failure in the capture step leaves the upload PENDING`() {
        withContext()
        mockRequestContext(listOf("*"))
        every { grantService.isStatusActive(userId) } returns true
        stubOwnedClientFile()
        stubClientOf()
        stubNewDocument()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        // The capture insert blows up (DB down mid-capture) — but the
        // document row was already committed in its own transaction.
        every {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.document_captures") }, any<Map<String, Any>>())
        } throws RuntimeException("db down")

        val resp = service.upload(UUID.fromString(fileId), pdfFile())

        // The upload still succeeds; capture reports PENDING so the
        // pipeline can reconcile it later.
        assertEquals("PENDING", resp.captureStatus)
        verify(exactly = 0) {
            audit.record(
                AuditRecorder.Actions.DOCUMENT_CAPTURED,
                any(), any(), any(), any(), any()
            )
        }
        // P0-1: PENDING (no CAPTURED transition) ⇒ no outbox row either.
        verify(exactly = 0) {
            outboxStore.insertDocumentCaptured(any(), any(), any())
        }
    }
}
