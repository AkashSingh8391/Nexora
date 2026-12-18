package com.haawks.core.service

import com.haawks.core.dto.ClientFileResponse
import com.haawks.core.dto.MediaDocument
import com.haawks.core.storage.WasabiStorageService
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Firm-wide media listing (Videos / Photos / Audio sections): live rows only,
 * tenant-scoped, filtered to the caller's accessible client files and to the
 * requested MIME family (MIME prefix OR extension fallback).
 */
class MediaServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val clientFileService: ClientFileService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val service = DocumentOpsService(jdbc, clientFileService, wasabi, audit)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val cfA = "dddddddd-dddd-dddd-dddd-dddddddddddd"
    private val cfB = "eeeeeeee-0000-0000-0000-000000000002"

    @BeforeEach
    fun setUp() { TenantContext.set(tenantId, firmId) }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    private fun cfResp(id: String) = ClientFileResponse(
        id = id,
        clientId = "client-1",
        matterRef = "DEFAULT",
        name = "Default File - $id",
        description = null,
        classification = null,
        tags = emptyList(),
        createdAt = Instant.parse("2026-01-01T00:00:00Z")
    )

    private fun row() = MediaDocument(
        documentId = "doc-1",
        clientFileId = cfA,
        clientFileName = "Default File - Acme",
        folderPath = "folder/sub",
        originalName = "clip.webm",
        mimeType = "video/webm",
        sizeBytes = 4811L,
        version = 1,
        uploadedAt = "2026-12-02T08:48:38Z"
    )

    @Test
    fun `lists live rows of the requested family across all accessible client files`() {
        every { clientFileService.list() } returns listOf(cfResp(cfA), cfResp(cfB))
        val params = slot<Map<String, Any>>()
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id") && it.contains("f.deleted_at IS NULL") },
                capture(params),
                any<RowMapper<MediaDocument>>()
            )
        } returns listOf(row())

        val result = service.firmMedia("video")

        assertEquals(1, result.size)
        assertEquals("clip.webm", result[0].originalName)
        // The caller's accessible client-file ids are the SQL filter, and
        // every row is tenant-scoped in the SQL (f.tenant_id = :tid).
        // Bound as a UUID[] — f.client_file_id is a uuid column (a String[]
        // has no `uuid = text` array operator in Postgres).
        assertContentEquals(
            arrayOf(UUID.fromString(cfA), UUID.fromString(cfB)),
            params.captured["cfids"] as Array<UUID>
        )
        assertEquals(tenantId, params.captured["tid"].toString())
        // video family: MIME prefix + the video extension fallback.
        assertEquals("video/", params.captured["mimePrefix"])
        val ext = params.captured["extPattern"] as String
        assertTrue(ext.contains("webm") && ext.contains("mp4"))
    }

    @Test
    fun `the image family uses the image prefix and image extensions`() {
        every { clientFileService.list() } returns listOf(cfResp(cfA))
        val params = slot<Map<String, Any>>()
        every {
            jdbc.query(match { it.contains("SELECT f.id, f.client_file_id") }, capture(params), any<RowMapper<MediaDocument>>())
        } returns emptyList()

        service.firmMedia("image")

        assertEquals("image/", params.captured["mimePrefix"])
        val ext = params.captured["extPattern"] as String
        assertTrue(ext.contains("png") && ext.contains("jpeg") && ext.contains("webp"))
    }

    @Test
    fun `the audio family uses the audio prefix and audio extensions`() {
        every { clientFileService.list() } returns listOf(cfResp(cfA))
        val params = slot<Map<String, Any>>()
        every {
            jdbc.query(match { it.contains("SELECT f.id, f.client_file_id") }, capture(params), any<RowMapper<MediaDocument>>())
        } returns emptyList()

        service.firmMedia("audio")

        assertEquals("audio/", params.captured["mimePrefix"])
        val ext = params.captured["extPattern"] as String
        assertTrue(ext.contains("mp3") && ext.contains("wav"))
    }

    @Test
    fun `an unknown media type is rejected before any query`() {
        every { clientFileService.list() } returns listOf(cfResp(cfA))
        assertThrows<IllegalArgumentException> { service.firmMedia("documents") }
        verify(exactly = 0) {
            jdbc.query(any<String>(), any<Map<String, Any>>(), any<RowMapper<MediaDocument>>())
        }
    }

    @Test
    fun `empty accessible set short-circuits to an empty list with no SQL`() {
        every { clientFileService.list() } returns emptyList()

        val result = service.firmMedia("video")

        assertTrue(result.isEmpty())
        verify(exactly = 0) {
            jdbc.query(any<String>(), any<Map<String, Any>>(), any<RowMapper<MediaDocument>>())
        }
    }
}
