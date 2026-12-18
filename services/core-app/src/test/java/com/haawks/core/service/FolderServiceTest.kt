package com.haawks.core.service

import com.haawks.core.dto.CreateFolderRequest
import com.haawks.core.dto.DocumentCategoryResponse
import com.haawks.core.dto.FolderResponse
import com.haawks.core.dto.UpdateFolderRequest
import com.haawks.core.exception.AccessDeniedException
import com.haawks.core.exception.ConflictException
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
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Sprint 3 — folder tree ops (§7.2): create with path computation, rename
 * with descendant re-pathing, move with cycle protection, and the
 * object-level grant gate.
 */
class FolderServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val clientFileService: ClientFileService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val service = FolderService(jdbc, audit, clientFileService)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val cfId = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd")
    private val rootId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val targetId = UUID.fromString("33333333-3333-3333-3333-333333333333")

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenantId, firmId)
        every { clientFileService.resolveClientFile(any()) } returns cfId
        every { clientFileService.callerUserIdForGrants() } returns userId
        justRun { clientFileService.enforceObjectGrant(any(), userId, any()) }
    }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    private fun stubFolderView(id: UUID, name: String, parentId: UUID? = null, path: String? = null) {
        val view = FolderResponse(
            id = id.toString(), name = name,
            parentId = parentId?.toString(), path = path ?: name, sortOrder = 0
        )
        every {
            jdbc.query(
                match { it.contains("SELECT id, name, parent_id, path, sort_order, folder_kind, financial_year_start, category_key FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<FolderResponse>>()
            )
        } returns listOf(view)
    }

    @Test
    fun `create a root folder computes the path and seals the event`() {
        stubFolderView(rootId, "Invoices")
        val params = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("INSERT INTO tenant_common.folders") }, capture(params)) } returns 1

        val resp = service.create(cfId, CreateFolderRequest(name = "Invoices"))
        assertEquals("Invoices", resp.name)
        assertEquals("Invoices", params.captured["path"])
        assertEquals(cfId, params.captured["cfid"])
        verify(exactly = 1) { audit.record(action = "folder.created", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `duplicate folder name is a 409, not a 500`() {
        every {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.folders") }, any<Map<String, Any>>())
        } answers { throw DuplicateKeyException("duplicate key value") }

        val ex = assertThrows<ConflictException> {
            service.create(cfId, CreateFolderRequest(name = "Invoices"))
        }
        assertTrue(ex.message!!.contains("already exists"))
    }

    @Test
    fun `a folder name containing a slash is rejected before any write`() {
        val ex = assertThrows<IllegalArgumentException> {
            service.create(cfId, CreateFolderRequest(name = "a/b"))
        }
        assertTrue(ex.message!!.contains("cannot contain"))
    }

    @Test
    fun `financial year outside supported range is rejected`() {
        val ex = assertThrows<IllegalArgumentException> {
            service.createFinancialYear(cfId, 2201)
        }
        assertTrue(ex.message!!.contains("between 1900 and 2200"))
        verify(exactly = 0) { clientFileService.resolveClientFile(any()) }
    }

    @Test
    fun `creating a financial year creates its category branch in the existing folder tree`() {
        every {
            jdbc.query(
                match { it.contains("folder_kind='FINANCIAL_YEAR'") },
                any<Map<String, Any>>(), any<RowMapper<UUID>>()
            )
        } returns emptyList()
        every {
            jdbc.query(
                match { it.contains("SELECT category_key FROM tenant_common.folders") },
                any<Map<String, Any>>(), any<RowMapper<String>>()
            )
        } returns emptyList()
        every {
            jdbc.query(
                match { it.contains("SELECT category_key, display_name, sort_order FROM tenant_common.document_categories") },
                any<Map<String, Any>>(), any<RowMapper<DocumentCategoryResponse>>()
            )
        } returns listOf(DocumentCategoryResponse("SOURCE_FINANCIAL_RECORDS", "Source Financial Records", 30))
        every {
            jdbc.query(
                match { it.contains("SELECT f.id, f.name, f.parent_id, f.path, f.sort_order, f.folder_kind") },
                any<Map<String, Any>>(), any<RowMapper<FolderResponse>>()
            )
        } returns emptyList()

        val result = service.createFinancialYear(cfId, 2024)

        assertTrue(result.isEmpty()) // The method returns the refreshed existing tree.
        verify(exactly = 2) {
            jdbc.update(match { it.contains("INSERT INTO tenant_common.folders") }, any<Map<String, Any>>())
        }
        verify(exactly = 2) { audit.record(action = AuditRecorder.Actions.FOLDER_CREATED, any(), any(), any(), any(), any()) }
    }

    @Test
    fun `rename recomputes the path and renumbers descendants`() {
        val parentId = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val currentRow: Triple<String, UUID?, String> = Triple("Old", parentId, "Parent/Old")
        every {
            jdbc.query(
                match { it.contains("SELECT name, parent_id, path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<String, UUID?, String>>>()
            )
        } returns listOf(currentRow)
        // Current parent's path (request has no parentId, so it is reused).
        every {
            jdbc.query(
                match { it.contains("SELECT path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf("Parent")
        // Ancestor check: the NEW parent's chain (same as current) does not
        // contain the folder being moved.
        every {
            jdbc.query(
                match { it.contains("SELECT parent_id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID?>>()
            )
        } returns emptyList()
        every {
            jdbc.update(match { it.contains("SET name = :name, parent_id = :parentId, path = :path") }, any<Map<String, Any>>())
        } returns 1
        // Descendant re-pathing: one child of the moved folder; that child
        // has no children of its own (level-scoped, or the breadth-first
        // rebuild in FolderService would loop forever on a constant stub).
        val child: Pair<UUID, String> = UUID.fromString("44444444-4444-4444-4444-444444444444") to "Sub"
        every {
            jdbc.query(
                match { it.contains("WHERE f.parent_id = :mid") },
                match<Map<String, Any>> { it["mid"] == rootId },
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns listOf(child)
        every {
            jdbc.query(
                match { it.contains("WHERE f.parent_id = :mid") },
                match<Map<String, Any>> { it["mid"] != rootId },
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns emptyList()
        every {
            jdbc.update(match { it.contains("UPDATE tenant_common.folders SET path = :p") }, any<Map<String, Any>>())
        } returns 1

        stubFolderView(rootId, "New", parentId = parentId, path = "Parent/New")

        service.update(cfId, rootId, UpdateFolderRequest(name = "New"))
        verify(exactly = 1) {
            jdbc.update(match { it.contains("SET name = :name, parent_id = :parentId, path = :path") }, any<Map<String, Any>>())
        }
        verify(exactly = 1) {
            jdbc.update(match { it.contains("UPDATE tenant_common.folders SET path = :p") }, any<Map<String, Any>>())
        }
        verify(exactly = 1) { audit.record(action = "folder.renamed", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a folder cannot be moved into its own sub-tree`() {
        val currentRow: Triple<String, UUID?, String> = Triple("A", null, "A")
        every {
            jdbc.query(
                match { it.contains("SELECT name, parent_id, path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<String, UUID?, String>>>()
            )
        } returns listOf(currentRow)
        // The NEW target's ancestor chain walks up to the folder itself → cycle.
        every {
            jdbc.query(
                match { it.contains("SELECT parent_id FROM tenant_common.folders WHERE id = :id") && it.contains("tenant_id = :tid") },
                match<Map<String, Any>> { it["id"] == targetId },
                any<RowMapper<UUID?>>()
            )
        } returns listOf(rootId)
        // target exists in this client file.
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(targetId)

        val ex = assertThrows<IllegalArgumentException> {
            service.update(cfId, rootId, UpdateFolderRequest(parentId = targetId.toString()))
        }
        assertTrue(ex.message!!.contains("own sub-tree"))
    }

    @Test
    fun `a folder cannot be moved into itself`() {
        val currentRow: Triple<String, UUID?, String> = Triple("A", null, "A")
        every {
            jdbc.query(
                match { it.contains("SELECT name, parent_id, path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<String, UUID?, String>>>()
            )
        } returns listOf(currentRow)

        val ex = assertThrows<IllegalArgumentException> {
            service.update(cfId, rootId, UpdateFolderRequest(parentId = rootId.toString(), parentChanged = true))
        }
        assertTrue(ex.message!!.contains("into itself"))
        // No row update or descendant re-pathing may happen on a self-move.
        verify(exactly = 0) {
            jdbc.update(match { it.contains("SET name = :name, parent_id = :parentId, path = :path") }, any<Map<String, Any>>())
        }
    }

    @Test
    fun `a folder can be moved back to the root`() {
        // The folder currently lives under `targetId` (a valid parent) and is
        // moved to the root: parentChanged=true + parentId=null.
        val currentRow: Triple<String, UUID?, String> = Triple("A", targetId, "Parent/A")
        every {
            jdbc.query(
                match { it.contains("SELECT name, parent_id, path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<String, UUID?, String>>>()
            )
        } returns listOf(currentRow)
        every {
            jdbc.query(
                match { it.contains("SELECT parent_id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID?>>()
            )
        } returns emptyList()
        val params = slot<Map<String, Any>>()
        every { jdbc.update(match { it.contains("SET name = :name, parent_id = :parentId, path = :path") }, capture(params)) } returns 1
        every {
            jdbc.update(match { it.contains("UPDATE tenant_common.folders SET path = :p") }, any<Map<String, Any>>())
        } returns 1
        // No children of the moved folder (the rebuild loop finds none).
        every {
            jdbc.query(
                match { it.contains("WHERE f.parent_id = :mid") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns emptyList()

        stubFolderView(rootId, "A", parentId = null, path = "A")

        val resp = service.update(cfId, rootId, UpdateFolderRequest(parentChanged = true))
        assertEquals(null, resp.parentId)
        assertEquals("A", resp.path) // recomputed from the (root) new parent
        // The write itself stores the NEW parent (null = root).
        assertEquals(null, params.captured["parentId"])
        verify(exactly = 1) { audit.record(action = "folder.moved", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a folder moved into another folder records the moved audit action`() {
        val currentRow: Triple<String, UUID?, String> = Triple("A", null, "A")
        every {
            jdbc.query(
                match { it.contains("SELECT name, parent_id, path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<String, UUID?, String>>>()
            )
        } returns listOf(currentRow)
        every {
            jdbc.query(
                match { it.contains("SELECT parent_id FROM tenant_common.folders") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID?>>()
            )
        } returns emptyList()
        // The new parent exists in this client file.
        every {
            jdbc.query(
                match { it.contains("SELECT id FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid") },
                any<Map<String, Any>>(),
                any<RowMapper<UUID>>()
            )
        } returns listOf(targetId)
        // The new parent's path (for recomputing the moved folder's path).
        every {
            jdbc.query(
                match { it.contains("SELECT path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf("Parent")
        every { jdbc.update(match { it.contains("SET name = :name, parent_id = :parentId, path = :path") }, any<Map<String, Any>>()) } returns 1
        every { jdbc.update(match { it.contains("UPDATE tenant_common.folders SET path = :p") }, any<Map<String, Any>>()) } returns 1
        every {
            jdbc.query(
                match { it.contains("WHERE f.parent_id = :mid") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns emptyList()

        stubFolderView(rootId, "A", parentId = targetId, path = "Parent/A")

        val resp = service.update(cfId, rootId, UpdateFolderRequest(parentChanged = true, parentId = targetId.toString()))
        assertEquals(targetId.toString(), resp.parentId)
        assertEquals("Parent/A", resp.path)
        verify(exactly = 1) { audit.record(action = "folder.moved", any(), any(), any(), any(), any()) }
    }

    @Test
    fun `the tree read is gated on the read grant`() {
        every { clientFileService.enforceObjectGrant(any(), userId, "read") } throws
            AccessDeniedException("No read grant")

        val ex = assertThrows<AccessDeniedException> { service.tree(cfId) }
        assertTrue(ex.message!!.contains("No read grant"))
        verify(exactly = 0) {
            jdbc.query(match { it.contains("ORDER BY f.sort_order") }, any<Map<String, Any>>(), any<RowMapper<FolderResponse>>())
        }
    }

    @Test
    fun `unknown parent folder is a 404 when creating a child`() {
        val parentId = UUID.fromString("99999999-9999-9999-9999-999999999999")
        every {
            jdbc.query(
                match { it.contains("SELECT path FROM tenant_common.folders WHERE id =") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns emptyList()

        val ex = assertThrows<IllegalArgumentException> {
            service.create(cfId, CreateFolderRequest(name = "Child", parentId = parentId.toString()))
        }
        assertTrue(ex.message!!.contains("Parent folder not found"))
    }
}
