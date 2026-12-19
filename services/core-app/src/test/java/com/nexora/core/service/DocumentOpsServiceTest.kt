package com.nexora.core.service

import com.nexora.core.exception.AccessDeniedException
import com.nexora.core.exception.ConflictException
import com.nexora.core.exception.NotFoundException
import com.nexora.core.storage.WasabiStorageService
import com.nexora.shared.tenant.TenantContext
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
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sprint 3 — document file ops: recycle bin + retention-aware delete
 * refusal, immediate purge, version restore, rename /
 * duplicate, and the object-level grant gate on every op.
 */
class DocumentOpsServiceTest {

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
    private fun stubDoc(id: UUID, retentionUntil: Instant?, deletedAt: Instant?, isLatest: Boolean = false, sha256: String? = "sha", clientFileId: UUID = cfId) {
        val row: Map<String, Any?> = mapOf<String, Any?>(
            "id" to id, "client_file_id" to clientFileId, "firm_id" to UUID.fromString(firmId), "folder_id" to null,
            "filename" to "report.pdf", "original_name" to "report.pdf",
            "mime_type" to "application/pdf", "size_bytes" to 100L,
            "sha256" to sha256, "storage_key" to storageKey, "version" to 1,
            "retention_until" to retentionUntil,
            "retention_timezone" to null,
            "is_latest" to isLatest,
            "uploaded_by" to null,
            "uploaded_at" to Instant.parse("2026-01-01T00:00:00Z"),
            "deleted_at" to deletedAt
        )
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.firm_id, f.folder_id, f.filename") && !it.contains("ORDER BY") },
                match<Map<String, Any?>> { it["id"] == id },
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(row)
    }

    // ── Recycle bin + retention refusal (§7.4, §8) ──────────────────────────

    @Test
    fun `delete refuses when the document is under active retention`() {
        val retention = Instant.now().plus(365, ChronoUnit.DAYS)
        stubDoc(docId, retention, null, isLatest = true)

        val ex = assertThrows<ConflictException> { service.delete(cfId, docId) }
        assertTrue(ex.message!!.contains("retention"))
        verify(exactly = 0) {
            jdbc.update(match { it.contains("SET deleted_at = NOW()") }, any<Map<String, Any>>())
        }
    }

    // ── Retention time zone (§8) ───────────────────────────────────────────

    @Test
    fun `set retention stores the entered IANA time zone alongside the expiry`() {
        stubDoc(docId, null, null, isLatest = true)
        val params = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("retention_until = :until") }, capture(params)) } returns 1

        val until = Instant.now().plus(7 * 365, ChronoUnit.DAYS)
        val res = service.setRetention(
            docId,
            com.nexora.core.dto.SetRetentionRequest(
                retentionClass = "RETENTION_7YR",
                retentionUntil = until.toString(),
                retentionTimezone = "Asia/Kolkata",
            )
        )

        assertEquals("Asia/Kolkata", res.retentionTimezone)
        assertEquals("Asia/Kolkata", params.captured["tz"])
        // the expiry instant is what gets stored — the zone only records where
        // that wall clock was entered, not a shift of the instant itself.
        assertEquals(java.sql.Timestamp.from(until), params.captured["until"])
    }

    @Test
    fun `set retention with no zone stores a null zone, preserving the legacy behaviour`() {
        stubDoc(docId, null, null, isLatest = true)
        val params = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("retention_until = :until") }, capture(params)) } returns 1

        val res = service.setRetention(
            docId,
            com.nexora.core.dto.SetRetentionRequest(
                retentionClass = "RETENTION_7YR",
                retentionUntil = Instant.now().plus(365, ChronoUnit.DAYS).toString(),
            )
        )

        assertNull(res.retentionTimezone)
        assertNull(params.captured["tz"])
    }

    @Test
    fun `set retention rejects an unknown IANA zone with a 400-style guard`() {
        stubDoc(docId, null, null, isLatest = true)

        val ex = assertThrows<IllegalArgumentException> {
            service.setRetention(
                docId,
                com.nexora.core.dto.SetRetentionRequest(
                    retentionClass = "RETENTION_7YR",
                    retentionUntil = Instant.now().plus(365, ChronoUnit.DAYS).toString(),
                    retentionTimezone = "Not/A_Zone",
                )
            )
        }
        assertTrue(ex.message!!.contains("not a valid IANA zone"))
        verify(exactly = 0) {
            jdbc.update(any<String>(), any<Map<String, Any>>())
        }
    }

    @Test
    fun `clear retention also clears the stored time zone`() {
        stubDoc(docId, null, null, isLatest = true)
        every { jdbc.update(match { it.contains("retention_class = NULL") }, any<Map<String, Any>>()) } returns 1

        val res = service.clearRetention(docId)

        assertEquals("", res.retentionUntil)
        assertNull(res.retentionTimezone)
        verify(exactly = 1) {
            jdbc.update(
                match { it.contains("retention_timezone = NULL") },
                any<Map<String, Any>>()
            )
        }
    }

    @Test
    fun `delete soft-deletes when no retention is active and seals the audit event`() {
        stubDoc(docId, null, null, isLatest = true)
        val params = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("SET deleted_at = NOW()") }, capture(params)) } returns 1

        val result = service.delete(cfId, docId)
        assertEquals(docId.toString(), result.documentId)
        assertEquals(true, result.deletable)
        verify(exactly = 1) { audit.record(action = "document.deleted", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `delete is refused at the SQL level when retention was set after the read`() {
        // In-memory read saw no retention, but a concurrent retention-set
        // makes the guarded UPDATE affect 0 rows → 409, never a silent delete.
        stubDoc(docId, null, null, isLatest = true)
        every { jdbc.update(match { it.contains("SET deleted_at = NOW()") }, any<Map<String, Any>>()) } returns 0

        val ex = assertThrows<ConflictException> { service.delete(cfId, docId) }
        assertTrue(ex.message!!.contains("retention"))
        verify(exactly = 0) { audit.record(action = "document.deleted", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `restore clears the recycle-bin marker on a soft-deleted document`() {
        stubDoc(docId, null, Instant.now(), isLatest = false)
        every { jdbc.update(match { it.contains("SET deleted_at = NULL") }, any<Map<String, Any>>()) } returns 1

        val restored = service.restore(cfId, docId)
        assertEquals(docId.toString(), restored.id)
        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET deleted_at = NULL") }, any<Map<String, Any>>())
        }
        verify(exactly = 1) { audit.record(action = "document.restored", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `restore of a live document is a 404, not a 500`() {
        stubDoc(docId, null, null, isLatest = true)
        every { jdbc.update(match { it.contains("SET deleted_at = NULL") }, any<Map<String, Any>>()) } returns 0

        assertThrows<NotFoundException> { service.restore(cfId, docId) }
    }

    @Test
    fun `explicit purge deletes a non-retained item immediately inside the recovery window`() {
        stubDoc(docId, null, Instant.now().minus(5, ChronoUnit.DAYS))
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf("$tenantId/$firmId/$cfId/$docId-report-v1.pdf")
        every { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, any<Map<String, Any>>()) } returns 1
        justRun { wasabi.delete(storageKey) }
        justRun { wasabi.delete("$tenantId/$firmId/$cfId/$docId-report-v1.pdf") }

        service.purge(cfId, docId)
        verify(exactly = 1) {
            jdbc.update(
                match<String> { it.contains("UPDATE tenant_common.tasks SET document_id = NULL") },
                match<Map<String, Any>> { it["id"] == docId }
            )
        }
        verify(exactly = 1) {
            jdbc.update(
                match<String> { it.contains("UPDATE tenant_common.share_links") && it.contains("revoked_at") },
                match<Map<String, Any>> { it["id"] == docId }
            )
        }
        verify(exactly = 1) {
            jdbc.update(match { it.contains("DELETE FROM tenant_common.file_versions") }, any<Map<String, Any>>())
        }
        verify(exactly = 1) { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, any<Map<String, Any>>()) }
        verify(exactly = 1) { wasabi.delete(storageKey) }
        verify(exactly = 1) { wasabi.delete("$tenantId/$firmId/$cfId/$docId-report-v1.pdf") }
        verify(exactly = 1) { audit.record(action = "document.deleted", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `purge refuses active retention without deleting rows or storage`() {
        stubDoc(docId, Instant.now().plus(365, ChronoUnit.DAYS), Instant.now())

        val ex = assertThrows<ConflictException> { service.purge(cfId, docId) }

        assertTrue(ex.message!!.contains("retention"))
        verify(exactly = 0) { wasabi.delete(any()) }
        verify(exactly = 0) { jdbc.update(match { it.startsWith("DELETE FROM tenant_common") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `purge is refused at the SQL level when retention was set after the read`() {
        // The immediate purge reaches the guarded DELETE. It matches 0 rows
        // (retention raced in), and the follow-up probe finds the document
        // still retention-held → 409.
        stubDoc(docId, null, Instant.now().minus(5, ChronoUnit.DAYS))
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns emptyList()
        // The guarded DELETE matches 0 rows (retention raced in), and the
        // follow-up probe finds the document still retention-held → 409.
        every { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, any<Map<String, Any>>()) } returns 0
        every { jdbc.query(match { it.contains("SELECT 1 FROM tenant_common.files") }, any<Map<String, Any>>(), any<RowMapper<Boolean>>()) } returns listOf(true)

        val ex = assertThrows<ConflictException> { service.purge(cfId, docId) }
        assertTrue(ex.message!!.contains("retention"))
    }

    @Test
    fun `purge of a live (not recycled) document is refused with a 409`() {
        stubDoc(docId, null, null) // deletedAt is null → not in the recycle bin
        val ex = assertThrows<ConflictException> { service.purge(cfId, docId) }
        assertTrue(ex.message!!.contains("not in the recycle bin"))
        verify(exactly = 0) { jdbc.update(any<String>(), any<Map<String, Any>>()) }
    }

    @Test
    fun `purge of a recycled document that vanished under the guard is a 404, not a 500`() {
        // Immediate staff purge reaches the SQL guard; the row is gone and it
        // is not retention-held → the not-in-bin 404 branch.
        stubDoc(docId, null, Instant.now().minus(5, ChronoUnit.DAYS))
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns emptyList()
        every { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, any<Map<String, Any>>()) } returns 0
        // Probe: the row is gone and it is not retention-held → the
        // not-in-bin 404 branch.
        every {
            jdbc.query(match { it.contains("SELECT 1 FROM tenant_common.files") }, any<Map<String, Any>>(), any<RowMapper<Boolean>>())
        } returns emptyList()

        assertThrows<NotFoundException> { service.purge(cfId, docId) }
    }

    @Test
    fun `purge rejects a document outside the requested client file`() {
        stubDoc(docId, null, Instant.now())

        val ex = assertThrows<NotFoundException> { service.purge(UUID.randomUUID(), docId) }

        assertTrue(ex.message!!.contains("this client file"))
        verify(exactly = 0) { clientFileService.enforceObjectGrant(any(), any(), any()) }
        verify(exactly = 0) { wasabi.delete(any()) }
    }

    // ── Versioning (§7.4) ────────────────────────────────────────────────────

    @Test
    fun `restoreVersion bumps the document to the historical object as a new version`() {
        // The document is at version 1; restoring the historical version-1
        // object produces a new version 2 that points at the old key.
        stubDoc(docId, null, null, isLatest = true)
        val versionRow: Map<String, Any> = mapOf<String, Any>(
            "version" to 1, "storage_key" to "historical-key", "size_bytes" to 73L, "sha256" to "sha1"
        )
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.file_versions") && it.contains("AND version = :v") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any>>>()
            )
        } returns listOf(versionRow)
        every { wasabi.copyObject("historical-key", any()) } returns "$cfId/$docId-v2"

        service.restoreVersion(docId, 1)
        verify(exactly = 1) { wasabi.copyObject("historical-key", any()) }

        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET version = :v, storage_key = :key") }, any<Map<String, Any>>())
        }
        verify(exactly = 1) {
            jdbc.update(
                match { it.contains("INSERT INTO tenant_common.file_versions") && it.contains("Restored from") },
                any<Map<String, Any>>()
            )
        }
        verify(exactly = 1) { audit.record(action = "document.version_restored", any(), any(), any(), any(), any()) }
    }

    // ── Rename / duplicate / gate ───────────────────────────────────────────

    @Test
    fun `rename rejects changing or dropping the original extension`() {
        stubDoc(docId, null, null)
        for (name in listOf("report.html", "report", ".pdf")) {
            assertThrows<IllegalArgumentException> {
                service.rename(docId, com.nexora.core.dto.RenameDocumentRequest(name))
            }
        }
    }

    @Test
    fun `rename updates the document and seals the event`() {
        stubDoc(docId, null, null)
        val params = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("SET original_name = :n") }, capture(params)) } returns 1

        service.rename(docId, com.nexora.core.dto.RenameDocumentRequest("final-report.pdf"))
        assertEquals("final-report.pdf", params.captured["n"])
        verify(exactly = 1) { audit.record(action = "document.renamed", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `duplicate copies the object and inserts a fresh version-1 document`() {
        stubDoc(docId, null, null)
        justRun { wasabi.copyObject(storageKey, any()) }
        every { wasabi.exists(storageKey) } returns true
        val insParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, capture(insParams)) } returns 1

        val resp = service.duplicate(docId, com.nexora.core.dto.DuplicateDocumentRequest())
        // A brand-new document id (distinct from the source), version 1.
        assertTrue(resp.newDocumentId.isNotEmpty())
        assertEquals(1, resp.version)
        assertEquals(cfId, insParams.captured["cfid"])
        // No destination requested → the copy lands beside its original (root here).
        assertNull(insParams.captured["fid2"])
        verify(exactly = 1) { wasabi.copyObject(storageKey, any()) }
        verify(exactly = 1) { audit.record(action = "document.duplicated", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `duplicate refuses with 409 when the source object is missing from storage`() {
        stubDoc(docId, null, null)
        every { wasabi.exists(storageKey) } returns false

        val ex = assertThrows<ConflictException> {
            service.duplicate(docId, com.nexora.core.dto.DuplicateDocumentRequest())
        }
        assertTrue(ex.message!!.contains("missing from storage"))
        verify(exactly = 0) { wasabi.copyObject(any(), any()) }
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    // ── Destination-folder validation (move/copy must not mix clients) ──────

    /** Stub the "folder belongs to this client file?" lookup with a match/no-match. */
    private fun stubMoveTarget(folderId: UUID, present: Boolean) {
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders WHERE id = :id AND client_file_id") },
                match<Map<String, Any?>> { it["id"] == folderId },
                any<RowMapper<UUID>>()
            )
        } returns (if (present) listOf(folderId) else emptyList())
    }

    @Test
    fun `duplicate into a destination folder of another client file is rejected`() {
        val otherCfFolder = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        stubDoc(docId, null, null)
        justRun { wasabi.copyObject(storageKey, any()) }
        stubMoveTarget(otherCfFolder, present = false)

        val ex = assertThrows<IllegalArgumentException> {
            service.duplicate(docId, com.nexora.core.dto.DuplicateDocumentRequest(folderId = otherCfFolder.toString()))
        }
        assertTrue(ex.message!!.contains("Destination folder"))
        verify(exactly = 0) { jdbc.update(match { it.contains("INSERT INTO tenant_common.files") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `move into a destination folder of another client file is rejected`() {
        val otherCfFolder = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        stubDoc(docId, null, null)
        stubMoveTarget(otherCfFolder, present = false)

        val ex = assertThrows<IllegalArgumentException> {
            service.move(docId, com.nexora.core.dto.MoveDocumentRequest(folderId = otherCfFolder.toString()))
        }
        assertTrue(ex.message!!.contains("Destination folder"))
        verify(exactly = 0) {
            jdbc.update(match { it.contains("UPDATE tenant_common.files SET folder_id") }, any<Map<String, Any>>())
        }
    }

    @Test
    fun `move into a folder of the document's own client file is accepted`() {
        val ownFolder = UUID.fromString("11111111-1111-1111-1111-111111111111")
        stubDoc(docId, null, null)
        stubMoveTarget(ownFolder, present = true)

        service.move(docId, com.nexora.core.dto.MoveDocumentRequest(folderId = ownFolder.toString()))
        verify(exactly = 1) {
            jdbc.update(
                match { it.contains("UPDATE tenant_common.files SET folder_id") },
                match<Map<String, Any>> { it["fid"] == ownFolder }
            )
        }
    }

    @Test
    fun `bulk copy into a destination folder of another client file is rejected`() {
        val otherCfFolder = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        stubDoc(docId, null, null)
        stubMoveTarget(otherCfFolder, present = false)

        val ex = assertThrows<IllegalArgumentException> {
            service.bulkCopy(cfId, listOf(docId), otherCfFolder)
        }
        assertTrue(ex.message!!.contains("Destination folder"))
    }

    @Test
    fun `bulk move into a destination folder of another client file is rejected`() {
        val otherCfFolder = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        stubMoveTarget(otherCfFolder, present = false)

        val ex = assertThrows<IllegalArgumentException> {
            service.bulkMove(cfId, listOf(docId), otherCfFolder)
        }
        assertTrue(ex.message!!.contains("Destination folder"))
    }

    @Test
    fun `a caller without the write grant is denied before any op runs`() {
        every { clientFileService.enforceObjectGrant(any(), userId, "write") } throws
            AccessDeniedException("No client-file grant")
        stubDoc(docId, null, null)

        assertThrows<AccessDeniedException> { service.delete(cfId, docId) }
        verify(exactly = 0) {
            jdbc.update(match { it.contains("SET deleted_at = NOW()") }, any<Map<String, Any>>())
        }
    }

    // ── Download checksum verification (Sprint 3 hardening) ────────────────

    private fun stubDownloadStream(bytes: ByteArray) {
        // Relaxed: `readAllBytes()`/`close()` are InputStream default methods
        // the service's `.use { }` block invokes; a strict mock would throw
        // on the unstubbed close().
        val stream = mockk<software.amazon.awssdk.core.ResponseInputStream<software.amazon.awssdk.services.s3.model.GetObjectResponse>>(relaxed = true)
        every { stream.readAllBytes() } returns bytes
        every { wasabi.download(any()) } returns stream
    }

    @Test
    fun `download succeeds when the stored bytes match the stored checksum`() {
        stubDoc(docId, null, null, sha256 = com.nexora.core.storage.Sha256.hex("pdf-bytes".toByteArray()))
        stubDownloadStream("pdf-bytes".toByteArray())

        val dl = service.download(docId)
        assertContentEquals("pdf-bytes".toByteArray(), dl.stream.readAllBytes())
    }

    @Test
    fun `download is rejected with 409 when the stored object is corrupt or tampered`() {
        stubDoc(docId, null, null, sha256 = com.nexora.core.storage.Sha256.hex("original".toByteArray()))
        stubDownloadStream("TAMPERED".toByteArray())

        val ex = assertThrows<ConflictException> { service.download(docId) }
        assertTrue(ex.message!!.contains("Checksum verification failed"))
    }

    @Test
    fun `download skips checksum verification for legacy rows without a stored sha`() {
        stubDoc(docId, null, null, sha256 = null)
        stubDownloadStream("anything".toByteArray())

        val dl = service.download(docId)
        assertContentEquals("anything".toByteArray(), dl.stream.readAllBytes())
    }
}
