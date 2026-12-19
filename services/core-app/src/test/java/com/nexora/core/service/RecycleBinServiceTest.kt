package com.nexora.core.service

import com.nexora.core.dto.ClientFileResponse
import com.nexora.core.dto.RecycleBinItem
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
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Firm-level (aggregate) recycle bin: paged + sorted across the caller's
 * accessible client files, read-only, "deleted by" derived from the audit
 * chain. The existing per-file delete/restore/retention behaviour is
 * untouched — this surface only lists.
 */
class RecycleBinServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val clientFileService: ClientFileService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val service = DocumentOpsService(jdbc, clientFileService, wasabi, audit)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val cfId = "dddddddd-dddd-dddd-dddd-dddddddddddd"

    @BeforeEach
    fun setUp() { TenantContext.set(tenantId, firmId) }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    private fun cfResp() = ClientFileResponse(
        id = cfId,
        clientId = "client-1",
        matterRef = "DEFAULT",
        name = "Default File - Acme",
        description = null,
        classification = null,
        tags = emptyList(),
        createdAt = Instant.parse("2026-01-01T00:00:00Z")
    )

    private fun item(): RecycleBinItem = RecycleBinItem(
        documentId = "doc-1",
        clientFileId = cfId,
        originalName = "old.pdf",
        mimeType = "application/pdf",
        sizeBytes = 42L,
        version = 1,
        deletedAt = "2026-05-01T12:00:00Z",
        clientName = "Acme",
        clientFileName = "Default File - Acme",
        deletedByName = "Alice",
        retentionUntil = null
    )

    @Test
    fun `firm recycle bin lists accessible soft-deleted rows with pagination`() {
        every { clientFileService.list() } returns listOf(cfResp())

        val countParams = slot<Map<String, Any>>()
        every {
            jdbc.query(match { it.contains("SELECT count(*) AS total") }, capture(countParams), any<RowMapper<Long>>())
        } returns listOf(3L)

        val pageParams = slot<Map<String, Any>>()
        every {
            jdbc.query(
                match { it.contains("SELECT f.id AS doc_id") },
                capture(pageParams),
                any<RowMapper<RecycleBinItem>>()
            )
        } returns listOf(item())

        val page = service.firmRecycleBin(0, 20, "deletedDate", "DESC")

        assertEquals(3L, page.totalElements)
        assertEquals(1, page.totalPages)
        assertTrue(page.items.size == 1)
        assertEquals("Acme", page.items[0].clientName)
        assertEquals("Alice", page.items[0].deletedByName)
        assertEquals("old.pdf", page.items[0].originalName)
        // the accessible client-file id is the SQL filter; size/offset drive
        // paging. Bound as a UUID[] — client_file_id is a uuid column (a
        // String[] has no `uuid = text` array operator in Postgres).
        assertContentEquals(arrayOf(UUID.fromString(cfId)), countParams.captured["cfids"] as Array<UUID>)
        assertEquals(20, pageParams.captured["limit"])
        assertEquals(0, pageParams.captured["offset"])
    }

    @Test
    fun `empty accessible set short-circuits to an empty page with no SQL`() {
        every { clientFileService.list() } returns emptyList()

        val page = service.firmRecycleBin(0, 20, "deletedDate", "DESC")

        assertEquals(0L, page.totalElements)
        assertTrue(page.items.isEmpty())
        assertTrue(!page.hasNext && !page.hasPrevious)
        verify(exactly = 0) { jdbc.query(any<String>(), any<Map<String, Any>>(), any<RowMapper<RecycleBinItem>>()) }
    }

    @Test
    fun `an unknown sort key is rejected before any query`() {
        every { clientFileService.list() } returns listOf(cfResp())
        assertThrows<IllegalArgumentException> { service.firmRecycleBin(0, 20, "bogus", "DESC") }
        verify(exactly = 0) { jdbc.query(any<String>(), any<Map<String, Any>>(), any<RowMapper<RecycleBinItem>>()) }
    }

    @Test
    fun `out-of-range page and size are rejected`() {
        every { clientFileService.list() } returns listOf(cfResp())
        assertThrows<IllegalArgumentException> { service.firmRecycleBin(0, 0, "name", "DESC") }
        assertThrows<IllegalArgumentException> { service.firmRecycleBin(0, 101, "name", "DESC") }
        assertThrows<IllegalArgumentException> { service.firmRecycleBin(-1, 20, "name", "DESC") }
        verify(exactly = 0) { jdbc.query(any<String>(), any<Map<String, Any>>(), any<RowMapper<RecycleBinItem>>()) }
    }

    @Test
    fun `deletedBy and clientName are accepted sort keys`() {
        every { clientFileService.list() } returns listOf(cfResp())
        every { jdbc.query(match { it.contains("SELECT count(*) AS total") }, any<Map<String, Any>>(), any<RowMapper<Long>>()) } returns listOf(0L)
        every { jdbc.query(match { it.contains("SELECT f.id AS doc_id") }, any<Map<String, Any>>(), any<RowMapper<RecycleBinItem>>()) } returns emptyList()

        assertEquals(0L, service.firmRecycleBin(0, 20, "deletedBy", "ASC").totalElements)
        assertEquals(0L, service.firmRecycleBin(0, 20, "clientName", "DESC").totalElements)
    }

    // ── Purge all ────────────────────────────────────────────────────────────

    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"

    @Test
    fun `purge all skips retention-protected and non-writable items, purges the rest`() {
        val docA = UUID.randomUUID() // writable + no retention → purged
        val docB = UUID.randomUUID() // retention-protected → skipped
        val docC = UUID.randomUUID() // lives in a client file without a write grant → skipped
        val docD = UUID.randomUUID() // inside the recovery window → immediate staff purge
        val cfUuid = UUID.fromString(cfId)
        val cf2 = UUID.randomUUID()
        val now = Instant.now()
        val retention = now.plus(10, java.time.temporal.ChronoUnit.DAYS)
        val oldDeletion = now.minus(31, java.time.temporal.ChronoUnit.DAYS)
        val recentDeletion = now.minus(2, java.time.temporal.ChronoUnit.DAYS)

        every { clientFileService.list() } returns listOf(cfResp())
        every { clientFileService.callerUserIdForGrants() } returns userId
        every { clientFileService.canAccess(cfUuid, userId, "write") } returns true
        every { clientFileService.canAccess(cf2, userId, "write") } returns false

        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.storage_key, f.retention_until") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(
            mapOf<String, Any?>("id" to docA, "client_file_id" to cfUuid, "storage_key" to "k/a", "retention_until" to null, "deleted_at" to oldDeletion, "recovery_days" to 30),
            mapOf<String, Any?>("id" to docB, "client_file_id" to cfUuid, "storage_key" to "k/b", "retention_until" to retention, "deleted_at" to oldDeletion, "recovery_days" to 30),
            mapOf<String, Any?>("id" to docC, "client_file_id" to cf2, "storage_key" to "k/c", "retention_until" to null, "deleted_at" to oldDeletion, "recovery_days" to 30),
            mapOf<String, Any?>("id" to docD, "client_file_id" to cfUuid, "storage_key" to "k/d", "retention_until" to null, "deleted_at" to recentDeletion, "recovery_days" to 30)
        )
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<String?>>()
            )
        } returns listOf("kv1", "kv2")

        val delParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, capture(delParams)) } returns 2
        every { jdbc.update(match { it.contains("DELETE FROM tenant_common.file_versions") }, any<Map<String, Any>>()) } returns 1
        val wasabiKeys = mutableListOf<String>()
        justRun { wasabi.delete(capture(wasabiKeys)) }

        val res = service.purgeAll()

        assertEquals(2, res.purged)
        assertEquals(1, res.skippedRetention)
        assertEquals(1, res.skippedNoWriteAccess)
        assertEquals(0, res.skippedRecoveryWindow)
        // Only the purgable doc's row is deleted; skipped docs are not in :ids.
        val ids = delParams.captured["ids"] as Array<*>
        assertContentEquals(listOf(docA, docD), ids.map { it as UUID })
        // Retention-protected storage object must never be deleted.
        assertTrue(wasabiKeys.containsAll(listOf("kv1", "kv2", "k/a", "k/d")))
        assertTrue(!wasabiKeys.contains("k/b") && !wasabiKeys.contains("k/c"))
        verify(exactly = 1) {
            audit.record(action = "document.recycle_bin_purged_all", any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `purge all with an empty bin is a no-op`() {
        every { clientFileService.list() } returns listOf(cfResp())
        every { clientFileService.callerUserIdForGrants() } returns userId
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.storage_key") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns emptyList()

        val res = service.purgeAll()
        assertEquals(0, res.purged)
        verify(exactly = 0) { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, any<Map<String, Any>>()) }
    }

    @Test
    fun `purge all with no accessible client files short-circuits`() {
        every { clientFileService.list() } returns emptyList()
        val res = service.purgeAll()
        assertEquals(0, res.purged)
        verify(exactly = 0) { jdbc.query(any<String>(), any<Map<String, Any>>(), any<RowMapper<Map<String, Any?>>>()) }
    }

    @Test
    fun `restore all skips retention-protected and non-writable items, restores the rest`() {
        val docA = UUID.randomUUID() // writable + no retention → restored
        val docB = UUID.randomUUID() // retention-protected → skipped
        val docC = UUID.randomUUID() // client file without a write grant → skipped
        val cfUuid = UUID.fromString(cfId)
        val cf2 = UUID.randomUUID()
        val retention = Instant.now().plus(10, java.time.temporal.ChronoUnit.DAYS)

        every { clientFileService.list() } returns listOf(cfResp())
        every { clientFileService.callerUserIdForGrants() } returns userId
        every { clientFileService.canAccess(cfUuid, userId, "write") } returns true
        every { clientFileService.canAccess(cf2, userId, "write") } returns false

        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.retention_until") },
                any<Map<String, Any>>(),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(
            mapOf<String, Any?>("id" to docA, "client_file_id" to cfUuid, "retention_until" to null),
            mapOf<String, Any?>("id" to docB, "client_file_id" to cfUuid, "retention_until" to retention),
            mapOf<String, Any?>("id" to docC, "client_file_id" to cf2, "retention_until" to null)
        )
        val updParams = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("UPDATE tenant_common.files") && it.contains("SET deleted_at = NULL") }, capture(updParams)) } returns 1

        val res = service.restoreAll()

        assertEquals(1, res.restored)
        assertEquals(1, res.skippedRetention)
        assertEquals(1, res.skippedNoWriteAccess)
        // Only the restorable doc is cleared; skipped docs are not in :ids.
        val ids = updParams.captured["ids"] as Array<*>
        assertContentEquals(listOf(docA), ids.map { it as UUID })
        verify(exactly = 1) {
            audit.record(action = "document.recycle_bin_restored_all", any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `purge all scoped to a selection only touches the chosen ids`() {
        val docA = UUID.randomUUID()
        val docB = UUID.randomUUID()
        val cfUuid = UUID.fromString(cfId)
        val retention = Instant.now().plus(10, java.time.temporal.ChronoUnit.DAYS)

        every { clientFileService.list() } returns listOf(cfResp())
        every { clientFileService.callerUserIdForGrants() } returns userId
        every { clientFileService.canAccess(cfUuid, userId, "write") } returns true

        val binParams = slot<Map<String, Any>>()
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.client_file_id, f.storage_key, f.retention_until") },
                capture(binParams),
                any<RowMapper<Map<String, Any?>>>()
            )
        } returns listOf(
            mapOf<String, Any?>("id" to docA, "client_file_id" to cfUuid, "storage_key" to "k/a", "retention_until" to null,
                "deleted_at" to Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS), "recovery_days" to 30)
        )
        every {
            jdbc.query(
                match { it.contains("SELECT storage_key FROM tenant_common.file_versions") },
                any<Map<String, Any>>(),
                any<RowMapper<String?>>()
            )
        } returns emptyList()
        every { jdbc.update(match { it.contains("DELETE FROM tenant_common.files") }, any<Map<String, Any>>()) } returns 1

        // The selection is docB only → docA (unselected) must not be bound into :ids.
        service.purgeAll(com.nexora.core.dto.RecycleBinBulkRequest(documentIds = listOf(docB.toString())))
        val boundIds = binParams.captured["ids"] as Array<*>
        assertContentEquals(listOf(docB), boundIds.map { it as UUID })
    }
}
