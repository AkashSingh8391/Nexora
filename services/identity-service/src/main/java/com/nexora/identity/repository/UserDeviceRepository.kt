package com.nexora.identity.repository

import com.nexora.identity.domain.UserDevice
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface UserDeviceRepository : JpaRepository<UserDevice, UUID> {
    fun findByTenantIdAndFirmIdAndUserIdAndRevokedAtIsNull(tenantId: UUID, firmId: UUID, userId: UUID): List<UserDevice>
    fun findByIdAndTenantIdAndFirmIdAndUserId(id: UUID, tenantId: UUID, firmId: UUID, userId: UUID): UserDevice?
}
