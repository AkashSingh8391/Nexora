package com.haawks.core.service

import com.haawks.core.dto.CreateFolderRequest
import com.haawks.core.dto.FolderResponse
import com.haawks.core.dto.DocumentCategoryResponse
import com.haawks.core.dto.UpdateFolderRequest
import com.haawks.core.exception.AccessDeniedException
import com.haawks.core.exception.NotFoundException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Sprint 3 — folder tree ops (§7.2): create / rename / reorder folders
 * under a client file.
 *
 * Folders live under a client file; the tree is a `parent_id` self-reference
 * (V1). `path` is the normalized, index-unique position
 * (`idx_folders_path` on tenant/client_file/path), so a duplicate sibling
 * name in the same parent surfaces as a 409. Renaming or moving a folder
 * rebuilds every descendant's path top-down.
 */
@Service
class FolderService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val audit: AuditRecorder,
    private val clientFileService: ClientFileService
) {

    /** The active caller id (for audit + grant checks); null when unauthenticated. */
    private fun caller(): String? = clientFileService.callerUserIdForGrants()

    @Transactional
    fun create(clientFileId: UUID, request: CreateFolderRequest): FolderResponse {
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)

        // The folder must live under a client file the caller can write to.
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        val name = request.name.trim()
        require(name.isNotEmpty() && name.length <= 255) { "Folder name must be 1-255 characters" }
        require(!name.any { it == '/' }) { "Folder names cannot contain '/'" }

        val parentId = request.parentId?.let { UUID.fromString(it) }
        val path = if (parentId == null) name else parentPath(clientFileId, parentId, tenantId) + "/" + name

        val id = UUID.randomUUID()
        try {
            jdbc.update(
                """
                INSERT INTO tenant_common.folders
                  (id, tenant_id, firm_id, client_file_id, name, parent_id, path, sort_order)
                VALUES (:id, :tid, :fid, :cfid, :name, :parentId, :path, :sort)
                """.trimIndent(),
                mapOf(
                    "id" to id, "tid" to tenantId, "fid" to firmId, "cfid" to cfId,
                    "name" to name, "parentId" to parentId, "path" to path,
                    "sort" to (request.sortOrder ?: 0)
                )
            )
        } catch (e: org.springframework.dao.DuplicateKeyException) {
            throw com.haawks.core.exception.ConflictException("A folder named '$name' already exists here")
        }

        audit.record(
            action = AuditRecorder.Actions.FOLDER_CREATED,
            resourceType = "folder",
            details = mapOf(
                "folder_id" to id.toString(),
                "client_file_id" to cfId.toString(),
                "name" to name, "parent_id" to parentId?.toString()
            ),
            actorUserId = userId,
            resourceId = id.toString()
        )
        return folderView(id, cfId, tenantId)
    }

    @Transactional
    fun update(clientFileId: UUID, folderId: UUID, request: UpdateFolderRequest): FolderResponse {
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "write")

        val current = jdbc.query(
            "SELECT name, parent_id, path FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL",
            mapOf("id" to folderId, "cfid" to cfId, "tid" to tenantId)
        ) { rs, _ ->
            Triple(rs.getString("name"), rs.getObject("parent_id", UUID::class.java), rs.getString("path"))
        }.firstOrNull() ?: throw NotFoundException("Folder not found")

        val newName = request.name?.trim() ?: current.first
        require(newName.isNotEmpty() && newName.length <= 255) { "Folder name must be 1-255 characters" }
        require(!newName.any { it == '/' }) { "Folder names cannot contain '/'" }

        // A RE-PARENT: explicit `parentChanged` (including a move back to the
        // ROOT, where parentId is null) or a legacy parentId-only request.
        // Without the flag a null parentId means "not supplied" → keep the
        // current parent (the rename path, unchanged behaviour).
        val isMove = request.parentChanged || request.parentId != null
        val newParent: UUID? = if (isMove) request.parentId?.let { UUID.fromString(it) } else current.second

        // Validate the destination FIRST (no DB reads beyond the guards), so
        // a bad destination fails with the right message even when the path
        // would not exist yet.
        if (isMove && newParent != null) {
            // A folder can never be its own parent — the sub-tree guard below
            // does not catch this one (a folder's own ancestor chain never
            // contains itself), so check it explicitly.
            require(newParent != folderId) { "Cannot move a folder into itself" }
            // Prevent moving a folder into its own subtree: the NEW parent's
            // ancestor chain must not reach the folder itself.
            require(findAncestor(folderId, newParent, cfId, tenantId) == null) {
                "Cannot move a folder into its own sub-tree"
            }
            // The new parent must exist in this client file (or be the root,
            // i.e. null — handled above). Rejects cross-client-file /
            // cross-firm destinations (a different file's folder is not
            // visible under the same tenant+file scope).
            if (newParent != current.second) {
                val p = jdbc.query(
                    "SELECT id FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL",
                    mapOf("id" to newParent, "cfid" to cfId, "tid" to tenantId)
                ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
                require(p != null) { "Parent folder not found" }
            }
        }

        // A rename or a move recomputes the path from the NEW parent (a
        // length/substring rewrite would break between siblings of
        // different depths).
        val newPath = when {
            request.name != null || isMove ->
                (newParent?.let { parentPath(clientFileId, it, tenantId) + "/" } ?: "") + newName
            else -> current.third
        }

        try {
            jdbc.update(
                """
                UPDATE tenant_common.folders
                SET name = :name, parent_id = :parentId, path = :path,
                    sort_order = COALESCE(:sort, sort_order), updated_at = NOW()
                    WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL
                """.trimIndent(),
                mapOf(
                    "name" to newName, "parentId" to newParent, "path" to newPath,
                    "sort" to request.sortOrder, "id" to folderId, "cfid" to cfId, "tid" to tenantId
                )
            )
        } catch (e: org.springframework.dao.DuplicateKeyException) {
            throw com.haawks.core.exception.ConflictException("A folder named '$newName' already exists here")
        }

        // Rebuild descendant paths top-down when the folder itself was
        // renamed or moved: a child's new path is its (new) parent's path +
        // its own name, so moving between siblings of different path
        // depths stays correct (a length-based substring rewrite would not).
        if (request.name != null || isMove) {
            rebuildDescendantPaths(folderId, newPath, cfId, tenantId)
        }

        if (request.name != null || request.parentId != null) {
            audit.record(
                action = AuditRecorder.Actions.FOLDER_RENAMED,
                resourceType = "folder",
                details = mapOf(
                    "folder_id" to folderId.toString(),
                    "from" to current.first, "to" to newName,
                    "parent_id" to newParent?.toString()
                ),
                actorUserId = userId,
                resourceId = folderId.toString()
            )
        }
        // A pure move (including back to the root) — record where it went.
        if (isMove) {
            audit.record(
                action = AuditRecorder.Actions.FOLDER_MOVED,
                resourceType = "folder",
                details = mapOf(
                    "folder_id" to folderId.toString(),
                    "client_file_id" to cfId.toString(),
                    "name" to newName,
                    "from_parent" to current.second?.toString(),
                    "to_parent" to newParent?.toString()
                ),
                actorUserId = userId,
                resourceId = folderId.toString()
            )
        }
        return folderView(folderId, cfId, tenantId)
    }

    @Transactional(readOnly = true)
    fun tree(clientFileId: UUID): List<FolderResponse> {
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "read")
        return jdbc.query(
            """
            SELECT f.id, f.name, f.parent_id, f.path, f.sort_order, f.folder_kind, f.financial_year_start, f.category_key
            FROM tenant_common.folders f
            WHERE f.client_file_id = :cfid AND f.tenant_id = :tid AND f.deleted_at IS NULL
            ORDER BY f.sort_order, f.name
            """.trimIndent(),
            mapOf("cfid" to cfId, "tid" to tenantId)
        ) { rs, _ ->
            FolderResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                name = rs.getString("name"),
                parentId = rs.getObject("parent_id", UUID::class.java)?.toString(),
                path = rs.getString("path"),
                sortOrder = rs.getInt("sort_order"),
                folderKind = rs.getString("folder_kind") ?: "CUSTOM",
                financialYearStart = rs.getObject("financial_year_start")?.let { (it as Number).toInt() },
                categoryKey = rs.getString("category_key")
            )
        }
    }

    /** Ensure the canonical FY → predefined category branches exist for this client file. */
    @Transactional
    fun createFinancialYear(clientFileId: UUID, startYear: Int): List<FolderResponse> {
        require(startYear in 1900..2200) { "Financial year must be between 1900 and 2200" }
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "write")
        ensureDefaultCategories(tenantId, firmId)

        val existingYearId = jdbc.query(
            "SELECT id FROM tenant_common.folders WHERE tenant_id=:tid AND client_file_id=:cfid AND folder_kind='FINANCIAL_YEAR' AND financial_year_start=:year AND deleted_at IS NULL",
            mapOf("tid" to tenantId, "cfid" to cfId, "year" to startYear)
        ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
        val yearId = existingYearId ?: run {
            val newYearId = UUID.randomUUID()
            val yearName = "FY $startYear-${startYear + 1}"
            jdbc.update(
                """INSERT INTO tenant_common.folders (id,tenant_id,firm_id,client_file_id,name,parent_id,path,sort_order,folder_kind,financial_year_start)
                   VALUES (:id,:tid,:fid,:cfid,:name,NULL,:name,0,'FINANCIAL_YEAR',:year)""",
                mapOf("id" to newYearId, "tid" to tenantId, "fid" to firmId, "cfid" to cfId, "name" to yearName, "year" to startYear)
            )
            audit.record(action = AuditRecorder.Actions.FOLDER_CREATED, resourceType = "folder",
                details = mapOf("folder_id" to newYearId.toString(), "client_file_id" to cfId.toString(), "folder_kind" to "FINANCIAL_YEAR", "financial_year_start" to startYear),
                actorUserId = userId, resourceId = newYearId.toString())
            newYearId
        }
        val existing = jdbc.query(
            "SELECT category_key FROM tenant_common.folders WHERE tenant_id=:tid AND client_file_id=:cfid AND parent_id=:pid AND folder_kind='CATEGORY' AND deleted_at IS NULL",
            mapOf("tid" to tenantId, "cfid" to cfId, "pid" to yearId)
        ) { rs, _ -> rs.getString("category_key") }.toSet()
        val categories = jdbc.query(
            "SELECT category_key, display_name, sort_order FROM tenant_common.document_categories WHERE tenant_id=:tid AND firm_id=:fid AND active=true ORDER BY sort_order, display_name",
            mapOf("tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> DocumentCategoryResponse(rs.getString("category_key"), rs.getString("display_name"), rs.getInt("sort_order")) }
        categories.filterNot { it.key in existing }.forEach { category ->
            val id = UUID.randomUUID()
            val path = "FY $startYear-${startYear + 1}/${category.name}"
            jdbc.update(
                """INSERT INTO tenant_common.folders (id,tenant_id,firm_id,client_file_id,name,parent_id,path,sort_order,folder_kind,category_key)
                   VALUES (:id,:tid,:fid,:cfid,:name,:pid,:path,:sort,'CATEGORY',:key)""",
                mapOf("id" to id, "tid" to tenantId, "fid" to firmId, "cfid" to cfId, "name" to category.name, "pid" to yearId, "path" to path, "sort" to category.sortOrder, "key" to category.key)
            )
            audit.record(action = AuditRecorder.Actions.FOLDER_CREATED, resourceType = "folder",
                details = mapOf("folder_id" to id.toString(), "client_file_id" to cfId.toString(), "folder_kind" to "CATEGORY", "category_key" to category.key, "parent_id" to yearId.toString()),
                actorUserId = userId, resourceId = id.toString())
        }
        return tree(clientFileId)
    }

    @Transactional
    fun categories(clientFileId: UUID): List<DocumentCategoryResponse> {
        val userId = caller() ?: throw AccessDeniedException("Unauthenticated")
        val tenantId = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val firmId = UUID.fromString(com.haawks.shared.tenant.TenantContext.firmId()!!)
        val cfId = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cfId, userId, "read")
        ensureDefaultCategories(tenantId, firmId)
        return jdbc.query(
            "SELECT category_key, display_name, sort_order FROM tenant_common.document_categories WHERE tenant_id=:tid AND firm_id=:fid AND active=true ORDER BY sort_order, display_name",
            mapOf("tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> DocumentCategoryResponse(rs.getString("category_key"), rs.getString("display_name"), rs.getInt("sort_order")) }
    }

    private fun ensureDefaultCategories(tenantId: UUID, firmId: UUID) {
        DEFAULT_CATEGORIES.forEach { (key, name, order) ->
            jdbc.update(
                """INSERT INTO tenant_common.document_categories (id,tenant_id,firm_id,category_key,display_name,sort_order)
                   VALUES (:id,:tid,:fid,:key,:name,:sort) ON CONFLICT (tenant_id,firm_id,category_key) DO NOTHING""",
                mapOf("id" to UUID.randomUUID(), "tid" to tenantId, "fid" to firmId, "key" to key, "name" to name, "sort" to order)
            )
        }
    }

    private companion object {
        val DEFAULT_CATEGORIES = listOf(
            Triple("IDENTITY_AML", "Identity & AML", 10),
            Triple("ENGAGEMENT_LETTERS", "Engagement Letters", 20),
            Triple("SOURCE_FINANCIAL_RECORDS", "Source Financial Records", 30),
            Triple("COMPLIANCE_OUTPUTS", "Compliance Outputs", 40),
            Triple("FILING_EVIDENCE", "Filing Evidence", 50),
            Triple("CLIENT_APPROVALS_SIGNATURES", "Client Approvals & Signatures", 60),
            Triple("WORKING_PAPERS", "Working Papers", 70),
            Triple("ADVICE_CORRESPONDENCE", "Advice & Correspondence", 80),
            Triple("INTERNAL_FIRM_RECORDS", "Internal Firm Records", 90)
        )
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun folderView(id: UUID, clientFileId: UUID, tenantId: UUID): FolderResponse =
        jdbc.query(
            "SELECT id, name, parent_id, path, sort_order, folder_kind, financial_year_start, category_key FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL",
            mapOf("id" to id, "cfid" to clientFileId, "tid" to tenantId)
        ) { rs, _ ->
            FolderResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                name = rs.getString("name"),
                parentId = rs.getObject("parent_id", UUID::class.java)?.toString(),
                path = rs.getString("path"),
                sortOrder = rs.getInt("sort_order"),
                folderKind = rs.getString("folder_kind") ?: "CUSTOM",
                financialYearStart = rs.getObject("financial_year_start")?.let { (it as Number).toInt() },
                categoryKey = rs.getString("category_key")
            )
        }.firstOrNull() ?: throw NotFoundException("Folder not found")

    /**
     * Rebuild the `path` of every descendant of [moved] breadth-first: a
     * node's new path is its parent's (already-updated) path + "/" + its own
     * name. Processing level by level means a grandchild's path is correct
     * once its parent's is, so a rename or cross-parent move stays
     * consistent regardless of how deep the tree is.
     */
    private fun rebuildDescendantPaths(moved: UUID, newPath: String, clientFileId: UUID, tenantId: UUID) {
        var currentLevel = listOf(Pair(moved, newPath))
        while (currentLevel.isNotEmpty()) {
            val nextLevel = mutableListOf<Pair<UUID, String>>()
            currentLevel.forEach { (parentId, parentPath) ->
                val children = jdbc.query(
                    """
                    SELECT f.id, f.name FROM tenant_common.folders f
                    WHERE f.parent_id = :mid AND f.client_file_id = :cfid AND f.tenant_id = :tid AND f.deleted_at IS NULL
                    """.trimIndent(),
                    mapOf("mid" to parentId, "cfid" to clientFileId, "tid" to tenantId)
                ) { rs, _ ->
                    rs.getObject("id", UUID::class.java) to rs.getString("name")
                }
                children.forEach { (childId, name) ->
                    val childPath = parentPath + "/" + name
                    jdbc.update(
                        "UPDATE tenant_common.folders SET path = :p WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid",
                        mapOf("p" to childPath, "id" to childId, "cfid" to clientFileId, "tid" to tenantId)
                    )
                    nextLevel.add(childId to childPath)
                }
            }
            currentLevel = nextLevel
        }
    }

    /** The parent folder's path (for computing a child's path). */
    private fun parentPath(clientFileId: UUID, parentId: UUID, tenantId: UUID): String {
        val row = jdbc.query(
            "SELECT path FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL",
            mapOf("id" to parentId, "cfid" to clientFileId, "tid" to tenantId)
        ) { rs, _ -> rs.getString("path") }.firstOrNull()
        require(row != null) { "Parent folder not found" }
        return row
    }

    /** True if [candidate] is an ancestor of [folderId] (prevents cycles). */
    private fun findAncestor(folderId: UUID, parentId: UUID, clientFileId: UUID, tenantId: UUID): UUID? {
        var current = parentId
        val seen = mutableSetOf<UUID>()
        while (seen.add(current)) {
            val row = jdbc.query(
                "SELECT parent_id FROM tenant_common.folders WHERE id = :id AND client_file_id = :cfid AND tenant_id = :tid",
                mapOf("id" to current, "cfid" to clientFileId, "tid" to tenantId)
            ) { rs, _ -> rs.getObject("parent_id", UUID::class.java) }.firstOrNull()
            if (row == null) return null
            if (row == folderId) return folderId
            current = row
        }
        return null
    }

    @Transactional
    fun deleteEmpty(clientFileId: UUID, folderId: UUID) {
        val actor = caller() ?: throw AccessDeniedException("Unauthenticated")
        val tenant = UUID.fromString(com.haawks.shared.tenant.TenantContext.tenantId()!!)
        val cf = clientFileService.resolveClientFile(clientFileId)
        clientFileService.enforceObjectGrant(cf, actor, "write")
        val params = mapOf("id" to folderId, "cf" to cf, "tenant" to tenant)
        val kind = jdbc.query(
            """SELECT folder_kind FROM tenant_common.folders WHERE id=:id AND tenant_id=:tenant
               AND client_file_id=:cf AND deleted_at IS NULL FOR UPDATE""", params
        ) { r, _ -> r.getString(1) ?: "CUSTOM" }.firstOrNull() ?: throw NotFoundException("Folder not found")
        require(kind == "CUSTOM") { "Default folders cannot be deleted." }
        val changed = jdbc.update(
            """UPDATE tenant_common.folders SET deleted_at=now()
               WHERE id=:id AND tenant_id=:tenant AND client_file_id=:cf
               AND NOT EXISTS (SELECT 1 FROM tenant_common.folders WHERE parent_id=:id AND deleted_at IS NULL)
               AND NOT EXISTS (SELECT 1 FROM tenant_common.files WHERE folder_id=:id AND deleted_at IS NULL)""", params)
        if (changed == 0) throw com.haawks.core.exception.ConflictException("Move the documents and subfolders first.")
        audit.record(action = "folder.deleted", resourceType = "folder", actorUserId = actor,
            resourceId = folderId.toString(), details = mapOf("client_file_id" to cf.toString()))
    }
}
