package com.nexora.core.repository

import com.nexora.core.domain.WorkGroupMember
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface WorkGroupMemberRepository : JpaRepository<WorkGroupMember, UUID> {
    fun findByWorkGroupIdAndTenantIdAndFirmId(workGroupId: UUID, tenantId: UUID, firmId: UUID): List<WorkGroupMember>
    fun findByUserIdAndTenantIdAndFirmId(userId: UUID, tenantId: UUID, firmId: UUID): List<WorkGroupMember>
    fun findByWorkGroupIdAndUserIdAndTenantIdAndFirmId(workGroupId: UUID, userId: UUID, tenantId: UUID, firmId: UUID): WorkGroupMember?
    fun deleteByWorkGroupIdAndUserIdAndTenantIdAndFirmId(workGroupId: UUID, userId: UUID, tenantId: UUID, firmId: UUID)
}
