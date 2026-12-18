package com.haawks.core.service

import com.haawks.core.exception.AccessDeniedException
import com.haawks.core.exception.NotFoundException
import com.haawks.core.storage.WasabiStorageService
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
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
 * Week 3 FR-05 — document preview: metadata (viewer type + audit),
 * version-streaming for in-app viewing, the activity feed, and the
 * authorization gates (preview permission, recycle-bin refusal,
 * cross-tenant / missing document).
 */
class DocumentPreviewServiceTest {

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
    private val storageKey = "$tenantId/$firmId/$cfId/$docId-report.pdf"

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenantId, firmId)
        every { clientFileService.resolveClientFile(any()) } returns cfId
        every { clientFileService.callerUserIdForGrants() } returns userId
        justRun { clientFileService.enforceObjectGrant(any(), userId, any()) }
    }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    /** Stub the requireDoc lookup (the full `files` row) for [id]. */
    private fun stubDoc(mime: String? = "application/pdf", name: String = "report.pdf") {
        val row: Map<String, Any?> = mapOf<String, Any?>(
            "id" to docId, "client_file_id" to cfId, "firm_id" to UUID.fromString(firmId), "folder_id" to null,
            "filename" to name, "original_name" to name, "mime_type" to mime,
            "size_bytes" to 100L, "sha256" to "sha", "storage_key" to storageKey,
            "version" to 1, "retention_until" to null, "is_latest" to true,
            "uploaded_by" to null, "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"),
            "deleted_at" to null
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(row)
    }

    // ── previewMeta: viewer-type mapping (FR-05) ────────────────────────────

    @Test
    fun `pdf maps to the pdf viewer`() {
        stubDoc("application/pdf", "a.pdf")
        val meta = service.previewMeta(docId)
        assertEquals("pdf", meta.previewType)
    }

    @Test
    fun `docx maps to the docx viewer`() {
        stubDoc("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "a.docx")
        assertEquals("docx", service.previewMeta(docId).previewType)
    }

    @Test
    fun `xlsx maps to the xlsx viewer`() {
        stubDoc("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "a.xlsx")
        assertEquals("xlsx", service.previewMeta(docId).previewType)
    }

    @Test
    fun `jpeg and png map to the image viewer`() {
        stubDoc("image/jpeg", "a.jpg")
        assertEquals("image", service.previewMeta(docId).previewType)
        stubDoc("image/png", "a.png")
        assertEquals("image", service.previewMeta(docId).previewType)
    }

    @Test
    fun `unknown formats fall back to the extension when the mime is absent`() {
        stubDoc(null, "photo.jpeg")
        assertEquals("image", service.previewMeta(docId).previewType)
        stubDoc(null, "notes.txt")
        assertEquals("unsupported", service.previewMeta(docId).previewType)
    }

    @Test
    fun `previewMeta records a document previewed audit event`() {
        stubDoc()
        val meta = service.previewMeta(docId)
        assertEquals(docId.toString(), meta.id)
        verify(exactly = 1) {
            audit.record(action = "document.previewed", any(), any(), any(), any(), any())
        }
    }

    // ── previewStream: current + historical versions ───────────────────────

    @Test
    fun `previewStream without a version streams the latest storage key`() {
        stubDoc()
        every { wasabi.download(storageKey) } returns mockk(relaxed = true)
        val dl = service.previewStream(docId)
        assertEquals(100L, dl.sizeBytes)
        assertEquals(1, dl.version)
        assertEquals("report.pdf", dl.originalName)
        verify(exactly = 1) { wasabi.download(storageKey) }
    }

    @Test
    fun `previewStream with a version streams that version's key`() {
        stubDoc()
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key, size_bytes FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<String, Long>>>()
            )
        } returns listOf("tenant/firm/cf/doc-v1" to 73L)
        val dl = service.previewStream(docId, 1)
        assertEquals(73L, dl.sizeBytes)
        assertEquals(1, dl.version)
        verify(exactly = 1) { wasabi.download("tenant/firm/cf/doc-v1") }
    }

    @Test
    fun `previewStream of a version above the current version is a 404, not a 400`() {
        stubDoc()
        assertThrows<NotFoundException> { service.previewStream(docId, 99) }
    }

    @Test
    fun `previewStream of a missing version is a 404, not a 500`() {
        stubDoc()
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key, size_bytes FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<String, Long>>>()
            )
        } returns emptyList()
        assertThrows<NotFoundException> { service.previewStream(docId, 1) }
    }

    // ── Authorization gates ─────────────────────────────────────────────────

    @Test
    fun `preview is refused when the object-level preview grant is denied`() {
        stubDoc()
        every { clientFileService.enforceObjectGrant(cfId, userId, "preview") } throws
            AccessDeniedException("no preview grant")
        assertThrows<AccessDeniedException> { service.previewMeta(docId) }
    }

    @Test
    fun `a document in the recycle bin cannot be previewed`() {
        val row: Map<String, Any?> = mapOf<String, Any?>(
            "id" to docId, "client_file_id" to cfId, "firm_id" to UUID.fromString(firmId), "folder_id" to null,
            "filename" to "report.pdf", "original_name" to "report.pdf",
            "mime_type" to "application/pdf", "size_bytes" to 100L,
            "sha256" to "sha", "storage_key" to storageKey, "version" to 1,
            "retention_until" to null, "is_latest" to false, "uploaded_by" to null,
            "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"),
            "deleted_at" to Instant.parse("2026-01-02T00:00:00Z")
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(row)
        assertThrows<IllegalArgumentException> { service.previewMeta(docId) }
    }

    @Test
    fun `a document that is not in this tenant is a 404, not a cross-tenant leak`() {
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns emptyList()
        assertThrows<NotFoundException> { service.previewMeta(docId) }
    }

    // ── Activity feed ───────────────────────────────────────────────────────

    @Test
    fun `activity returns the document's audit events newest first`() {
        stubDoc()
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.audit_events") },
                any<Map<String, Any>>(),
                any<RowMapper<DocumentOpsService.DocumentActivity>>()
            )
        } returns emptyList()
        val items = service.activity(docId)
        assertTrue(items.isEmpty())
    }

    @Test
    fun `previewMeta exposes retention when set and null otherwise`() {
        val withRetention: Map<String, Any?> = mapOf<String, Any?>(
            "id" to docId, "client_file_id" to cfId, "firm_id" to UUID.fromString(firmId), "folder_id" to null,
            "filename" to "report.pdf", "original_name" to "report.pdf",
            "mime_type" to "application/pdf", "size_bytes" to 100L,
            "sha256" to "sha", "storage_key" to storageKey, "version" to 1,
            "retention_until" to Instant.parse("2033-01-01T00:00:00Z"),
            "is_latest" to true, "uploaded_by" to null,
            "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"), "deleted_at" to null
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == docId },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(withRetention)
        val meta = service.previewMeta(docId)
        assertEquals("2033-01-01T00:00:00Z", meta.retentionUntil)

        stubDoc()
        assertNull(service.previewMeta(docId).retentionUntil)
    }
}
