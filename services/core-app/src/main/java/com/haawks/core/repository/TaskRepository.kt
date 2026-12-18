package com.haawks.core.repository

import com.haawks.core.domain.Task
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface TaskRepository : JpaRepository<Task, UUID> {
    fun findByFirmIdAndTenantIdAndDeletedAtIsNull(firmId: UUID, tenantId: UUID): List<Task>
    fun findByWorkGroupIdAndFirmIdAndTenantIdAndDeletedAtIsNull(workGroupId: UUID, firmId: UUID, tenantId: UUID): List<Task>
    fun findByIdAndFirmIdAndTenantIdAndDeletedAtIsNull(id: UUID, firmId: UUID, tenantId: UUID): Task?
}
