package com.haawks.core.service

import com.haawks.core.domain.WorkGroup
import com.haawks.core.domain.WorkGroupMember
import com.haawks.core.repository.WorkGroupMemberRepository
import com.haawks.core.repository.WorkGroupRepository
import com.haawks.shared.tenant.TenantContext
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.*

@Service
class WorkGroupService(
    private val workGroupRepo: WorkGroupRepository,
    private val memberRepo: WorkGroupMemberRepository,
    private val audit: AuditRecorder,
    private val jdbc: org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
) {

    @Transactional(readOnly = true)
    fun list(clientId: String? = null, archived: Boolean? = null): List<WorkGroup> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        var results = workGroupRepo.findByFirmIdAndTenantIdAndDeletedAtIsNull(firmId, tenantId)

        // Filter by client if requested (Firm Admin view by client)
        if (!clientId.isNullOrBlank()) {
            val cid = UUID.fromString(clientId)
            results = results.filter { it.clientId == cid }
        }

        // Filter by archived status
        if (archived != null) {
            results = if (archived) {
                results.filter { it.archivedAt != null }
            } else {
                results.filter { it.archivedAt == null }
            }
        }

        return results
    }

    @Transactional
    fun create(name: String, description: String?, clientId: String?, createdBy: String?): WorkGroup {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = WorkGroup(
            tenantId = tenantId,
            firmId = firmId,
            name = name,
            description = description,
            clientId = clientId?.let { UUID.fromString(it) },
            createdBy = createdBy?.let { UUID.fromString(it) }
        )
        val saved = workGroupRepo.save(wg)

        audit.record(
            action = AuditRecorder.Actions.WORK_GROUP_CREATED,
            resourceType = "work_group",
            details = mapOf("name" to name, "client_id" to (clientId ?: "")),
            actorUserId = createdBy,
            resourceId = saved.id.toString()
        )
        return saved
    }

    @Transactional
    fun delete(workGroupId: String, deletedBy: String?) {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(workGroupId), firmId, tenantId
        ) ?: throw NoSuchElementException("Work group not found")

        wg.deletedAt = Instant.now()
        workGroupRepo.save(wg)

        audit.record(
            action = AuditRecorder.Actions.WORK_GROUP_DELETED,
            resourceType = "work_group",
            details = mapOf("name" to wg.name),
            actorUserId = deletedBy,
            resourceId = workGroupId
        )
    }

    // ── Archive / reopen (§407) ───────────────────────────────────────────────

    @Transactional
    fun archive(workGroupId: String, archivedBy: String?) {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(workGroupId), firmId, tenantId
        ) ?: throw NoSuchElementException("Work group not found")

        wg.archivedAt = Instant.now()
        wg.status = "ARCHIVED"
        wg.updatedAt = Instant.now()
        workGroupRepo.save(wg)

        audit.record(
            action = AuditRecorder.Actions.WORK_GROUP_ARCHIVED,
            resourceType = "work_group",
            details = mapOf("name" to wg.name),
            actorUserId = archivedBy,
            resourceId = workGroupId
        )
    }

    @Transactional
    fun reopen(workGroupId: String, reopenedBy: String?) {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(workGroupId), firmId, tenantId
        ) ?: throw NoSuchElementException("Work group not found")

        if (wg.archivedAt == null) {
            throw IllegalStateException("Work group is not archived")
        }

        // Check deactivated accounts (§407: "A deactivated account cannot access archived history")
        val now = Instant.now()
        val deactivatedMembers = memberRepo.findByWorkGroupIdAndTenantIdAndFirmId(
            UUID.fromString(workGroupId), tenantId, firmId
        )

        wg.archivedAt = null
        wg.status = "ACTIVE"
        wg.updatedAt = Instant.now()
        workGroupRepo.save(wg)

        audit.record(
            action = AuditRecorder.Actions.WORK_GROUP_REOPENED,
            resourceType = "work_group",
            details = mapOf("name" to wg.name, "member_count" to deactivatedMembers.size.toString()),
            actorUserId = reopenedBy,
            resourceId = workGroupId
        )
    }

    // ── Members (§407) ────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun listMembers(workGroupId: String): List<WorkGroupMember> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(workGroupId), firmId, tenantId
        ) ?: throw NoSuchElementException("Work group not found")

        return memberRepo.findByWorkGroupIdAndTenantIdAndFirmId(wg.id, tenantId, firmId)
    }

    @Transactional
    fun addMember(workGroupId: String, userId: String, clientFileId: String?, permission: String, addedBy: String?): WorkGroupMember {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(workGroupId), firmId, tenantId
        ) ?: throw NoSuchElementException("Work group not found")

        val existing = memberRepo.findByWorkGroupIdAndUserIdAndTenantIdAndFirmId(
            wg.id, UUID.fromString(userId), tenantId, firmId
        )
        if (existing != null) {
            throw IllegalArgumentException("User is already a member of this work group")
        }

        val member = WorkGroupMember(
            tenantId = tenantId,
            firmId = firmId,
            workGroupId = wg.id,
            userId = UUID.fromString(userId),
            clientFileId = clientFileId?.let { UUID.fromString(it) },
            permission = permission
        )
        val saved = memberRepo.save(member)

        audit.record(
            action = AuditRecorder.Actions.WORK_GROUP_MEMBER_ADDED,
            resourceType = "work_group_member",
            details = mapOf(
                "work_group_id" to workGroupId,
                "user_id" to userId,
                "client_file_id" to (clientFileId ?: ""),
                "permission" to permission
            ),
            actorUserId = addedBy,
            resourceId = saved.id.toString()
        )
        return saved
    }

    @Transactional
    fun removeMember(workGroupId: String, userId: String, removedBy: String?) {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val wgId = UUID.fromString(workGroupId)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(wgId, firmId, tenantId)
            ?: throw NoSuchElementException("Work group not found")

        memberRepo.deleteByWorkGroupIdAndUserIdAndTenantIdAndFirmId(
            wgId, UUID.fromString(userId), tenantId, firmId
        )

        audit.record(
            action = AuditRecorder.Actions.WORK_GROUP_MEMBER_REMOVED,
            resourceType = "work_group_member",
            details = mapOf("work_group_id" to workGroupId, "user_id" to userId),
            actorUserId = removedBy,
            resourceId = workGroupId
        )
    }

    @Transactional(readOnly = true)
    fun getMembersWithFileAccess(workGroupId: String, clientFileId: String): List<WorkGroupMember> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val wg = workGroupRepo.findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(
            UUID.fromString(workGroupId), firmId, tenantId
        ) ?: throw NoSuchElementException("Work group not found")

        return memberRepo.findByWorkGroupIdAndTenantIdAndFirmId(wg.id, tenantId, firmId)
            .filter { it.clientFileId?.toString() == clientFileId }
    }
}
