package com.haawks.core.controller

import com.haawks.core.api.RequestContexts
import com.haawks.core.api.middleware.RequirePermission
import com.haawks.core.dto.WorkGroupMemberRequest
import com.haawks.core.dto.WorkGroupRequest
import com.haawks.core.service.WorkGroupService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.*

@RestController
@RequestMapping("/api/v1/work-groups")
class WorkGroupController(private val workGroupService: WorkGroupService) {

    /** Firm Admin view: list work groups, optionally filtered by client. */
    @GetMapping
    @RequirePermission("work_group:read")
    fun list(@RequestParam(required = false) clientId: String?,
             @RequestParam(required = false) archived: Boolean?): ResponseEntity<List<Map<String, Any?>>> {
        val groups = workGroupService.list(clientId, archived)
        return ResponseEntity.ok(groups.map { g ->
            mapOf(
                "id" to g.id.toString(),
                "name" to g.name,
                "description" to g.description,
                "clientId" to g.clientId?.toString(),
                "status" to g.status,
                "archivedAt" to g.archivedAt?.toString(),
                "createdAt" to g.createdAt.toString()
            )
        })
    }

    @PostMapping
    @RequirePermission("work_group:write")
    fun create(@Valid @RequestBody req: WorkGroupRequest): ResponseEntity<Map<String, Any?>> {
        val createdBy = RequestContexts.actingUserId()

        val wg = workGroupService.create(req.name, req.description, req.clientId, createdBy)
        return ResponseEntity.ok(mapOf(
            "id" to wg.id.toString(),
            "name" to wg.name,
            "description" to wg.description,
            "clientId" to wg.clientId?.toString(),
            "status" to wg.status,
            "createdAt" to wg.createdAt.toString()
        ))
    }

    @DeleteMapping("/{workGroupId}")
    @RequirePermission("work_group:write")
    fun delete(@PathVariable workGroupId: String): ResponseEntity<Void> {
        val deletedBy = RequestContexts.actingUserId()
        workGroupService.delete(workGroupId, deletedBy)
        return ResponseEntity.noContent().build()
    }

    // ── Archive / reopen (§407) ───────────────────────────────────────────────

    @PostMapping("/{workGroupId}/archive")
    @RequirePermission("work_group:write")
    fun archive(@PathVariable workGroupId: String): ResponseEntity<Void> {
        val archivedBy = RequestContexts.actingUserId()
        workGroupService.archive(workGroupId, archivedBy)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{workGroupId}/reopen")
    @RequirePermission("work_group:write")
    fun reopen(@PathVariable workGroupId: String): ResponseEntity<Void> {
        val reopenedBy = RequestContexts.actingUserId()
        workGroupService.reopen(workGroupId, reopenedBy)
        return ResponseEntity.noContent().build()
    }

    // ── Members (§407) ────────────────────────────────────────────────────────

    @GetMapping("/{workGroupId}/members")
    @RequirePermission("work_group:read")
    fun listMembers(@PathVariable workGroupId: String): ResponseEntity<List<Map<String, Any?>>> {
        val members = workGroupService.listMembers(workGroupId)
        return ResponseEntity.ok(members.map { m ->
            mapOf(
                "id" to m.id.toString(),
                "userId" to m.userId.toString(),
                "clientFileId" to m.clientFileId?.toString(),
                "permission" to m.permission,
                "joinedAt" to m.joinedAt.toString()
            )
        })
    }

    @PostMapping("/{workGroupId}/members")
    @RequirePermission("user:manage")
    fun addMember(@PathVariable workGroupId: String,
                  @Valid @RequestBody req: WorkGroupMemberRequest): ResponseEntity<Map<String, Any?>> {
        val addedBy = RequestContexts.actingUserId()

        val member = workGroupService.addMember(workGroupId, req.userId, req.clientFileId, req.permission, addedBy)
        return ResponseEntity.ok(mapOf(
            "id" to member.id.toString(),
            "userId" to member.userId.toString(),
            "clientFileId" to member.clientFileId?.toString(),
            "permission" to member.permission,
            "joinedAt" to member.joinedAt.toString()
        ))
    }

    @DeleteMapping("/{workGroupId}/members/{userId}")
    @RequirePermission("user:manage")
    fun removeMember(@PathVariable workGroupId: String,
                     @PathVariable userId: String): ResponseEntity<Void> {
        val removedBy = RequestContexts.actingUserId()
        workGroupService.removeMember(workGroupId, userId, removedBy)
        return ResponseEntity.noContent().build()
    }
}
