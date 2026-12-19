package com.nexora.core.service

import com.nexora.core.exception.AccessDeniedException
import com.nexora.core.exception.NotFoundException
import com.nexora.core.storage.WasabiStorageService
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * General Inbox (Mode A) OCR read surface + the NULL client_file_id fix:
 *  - `GET /api/v1/inbox/documents/{docId}/extraction` (inboxOcrExtraction)
 *    authorizes an inbox document (client_file_id IS NULL) through the
 *    active-account + firm-ownership gate and returns the four-state OCR
 *    projection — a clean response, never an NPE/500.
 *  - The client-file endpoint (ocrExtraction) now cross-checks the path
 *    against the document's ACTUAL client-file relationship: an inbox doc or
 *    a doc in a different client file is a 404, not a 500.
 */
class InboxOcrExtractionServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val clientFileService: ClientFileService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val service = DocumentOpsService(jdbc, clientFileService, wasabi, audit)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val cfId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd")
    private val docId = UUID.fromString("eeeeeeee-0000-0000-0000-000000000001")
    private val storageKey = "$tenantId/$firmId/inbox/$docId-statement.png"

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenantId, firmId)
        every { clientFileService.callerUserIdForGrants() } returns userId
        every { clientFileService.resolveClientFile(any()) } returns cfId
        every { clientFileService.accountIsActive(userId) } returns true
        justRun { clientFileService.enforceObjectGrant(any(), userId, any()) }
        // No OCR job / result rows by default → the PENDING state.
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.document_processing_jobs") },
                any<Map<String, Any?>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns emptyList()
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.extraction_results") },
                any<Map<String, Any?>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns emptyList()
    }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    /** Stub the requireDoc lookup for [docId] as an inbox (NULL client file)
     *  document owned by the bound firm. */
    private fun stubInboxDoc() {
        val row: Map<String, Any?> = mapOf<String, Any?>(
            "id" to docId, "client_file_id" to null, "firm_id" to UUID.fromString(firmId),
            "folder_id" to null, "filename" to "statement.png", "original_name" to "statement.png",
            "mime_type" to "image/png", "size_bytes" to 100L, "sha256" to "sha",
            "storage_key" to storageKey, "version" to 1, "retention_until" to null,
            "retention_timezone" to null, "is_latest" to true, "uploaded_by" to null,
            "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"), "deleted_at" to null,
            "status" to "REQUESTED", "is_starred" to false
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(row)
    }

    /** Stub a requireDoc lookup that belongs to a client file. */
    private fun stubClientFileDoc() {
        val row: Map<String, Any?> = mapOf<String, Any?>(
            "id" to docId, "client_file_id" to cfId, "firm_id" to UUID.fromString(firmId),
            "folder_id" to null, "filename" to "statement.png", "original_name" to "statement.png",
            "mime_type" to "image/png", "size_bytes" to 100L, "sha256" to "sha",
            "storage_key" to storageKey, "version" to 1, "retention_until" to null,
            "retention_timezone" to null, "is_latest" to true, "uploaded_by" to null,
            "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"), "deleted_at" to null,
            "status" to "REQUESTED", "is_starred" to false
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(row)
    }

    private fun stubJob(status: String) {
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.document_processing_jobs") },
                any<Map<String, Any?>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(
            mapOf("status" to status, "last_error" to null, "enqueued_at" to Instant.parse("2026-01-01T00:00:00Z"))
        )
    }

    private fun stubResult(status: String, combined: String?) {
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.extraction_results") },
                any<Map<String, Any?>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(
            mapOf(
                "status" to status, "last_error" to null, "total_pages" to 1,
                "failed_pages" to 0, "avg_confidence" to 0.88,
                "pages" to null, "combined" to combined, "method_counts" to null,
                "extracted_at" to Instant.parse("2026-01-01T00:05:00Z")
            )
        )
    }

    // ── inboxOcrExtraction: the General Inbox surface ─────────────────────────

    @Test
    fun `an inbox document reads OCR state without an NPE and returns PENDING when nothing is captured yet`() {
        stubInboxDoc()

        val resp = service.inboxOcrExtraction(docId)

        assertEquals("PENDING", resp.status)
        assertNull(resp.combinedText)
        assertEquals(docId.toString(), resp.documentId)
    }

    @Test
    fun `an inbox document with a SUCCESS result is COMPLETED with the extracted text`() {
        stubInboxDoc()
        stubJob("PROCESSED")
        stubResult("SUCCESS", "Bharat National Bank account statement text")

        val resp = service.inboxOcrExtraction(docId)

        assertEquals("COMPLETED", resp.status)
        assertEquals("Bharat National Bank account statement text", resp.combinedText)
        assertEquals(0.88, resp.avgConfidence!!, 0.0001)
        assertEquals(1, resp.totalPages)
    }

    @Test
    fun `an inbox document with a running job shows PROCESSING until the result row lands`() {
        stubInboxDoc()
        stubJob("QUEUED")

        val resp = service.inboxOcrExtraction(docId)

        assertEquals("PROCESSING", resp.status)
        assertNull(resp.combinedText)
    }

    @Test
    fun `an inbox document whose result row is FAILED reports FAILED`() {
        stubInboxDoc()
        stubJob("PROCESSED")
        stubResult("FAILED", null)

        val resp = service.inboxOcrExtraction(docId)

        assertEquals("FAILED", resp.status)
    }

    @Test
    fun `a filed inbox document (client_file_id set) is authorized through the object grant, not the firm gate`() {
        // The document was filed into cfId → the Mode B gate applies.
        stubClientFileDoc()
        val denied = AccessDeniedException("no grant")
        every { clientFileService.enforceObjectGrant(cfId, userId, "read") } throws denied

        assertThrows<AccessDeniedException> { service.inboxOcrExtraction(docId) }
    }

    @Test
    fun `a document not bound to any tenant row is a 404, not a 500`() {
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns emptyList()

        assertThrows<NotFoundException> { service.inboxOcrExtraction(docId) }
    }

    // ── ocrExtraction (client-file): the NULL client_file_id fix ───────────────

    @Test
    fun `the client-file endpoint refuses an inbox document with a 404, not an NPE`() {
        stubInboxDoc()

        val ex = assertThrows<NotFoundException> { service.ocrExtraction(docId, cfId) }
        assertTrue(ex.message!!.contains("not in a client file"))
    }

    @Test
    fun `the client-file endpoint refuses a document in a DIFFERENT client file`() {
        val otherCf = UUID.fromString("99999999-9999-9999-9999-999999999999")
        val row: Map<String, Any?> = mapOf<String, Any?>(
            "id" to docId, "client_file_id" to cfId, "firm_id" to UUID.fromString(firmId),
            "folder_id" to null, "filename" to "statement.png", "original_name" to "statement.png",
            "mime_type" to "image/png", "size_bytes" to 100L, "sha256" to "sha",
            "storage_key" to storageKey, "version" to 1, "retention_until" to null,
            "retention_timezone" to null, "is_latest" to true, "uploaded_by" to null,
            "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"), "deleted_at" to null,
            "status" to "REQUESTED", "is_starred" to false
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(row)

        assertThrows<NotFoundException> { service.ocrExtraction(docId, otherCf) }
    }

    @Test
    fun `the client-file endpoint still works for its own client file`() {
        stubClientFileDoc()
        stubJob("PROCESSED")
        stubResult("SUCCESS", "invoice text")

        val resp = service.ocrExtraction(docId, cfId)

        assertEquals("COMPLETED", resp.status)
        assertEquals("invoice text", resp.combinedText)
    }
}
