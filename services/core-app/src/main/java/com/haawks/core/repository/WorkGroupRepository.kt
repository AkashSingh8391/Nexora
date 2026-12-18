package com.haawks.core.repository

import com.haawks.core.domain.WorkGroup
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface WorkGroupRepository : JpaRepository<WorkGroup, UUID> {
    fun findByFirmIdAndTenantIdAndDeletedAtIsNull(firmId: UUID, tenantId: UUID): List<WorkGroup>
    fun findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(id: UUID, firmId: UUID, tenantId: UUID): WorkGroup?
}
