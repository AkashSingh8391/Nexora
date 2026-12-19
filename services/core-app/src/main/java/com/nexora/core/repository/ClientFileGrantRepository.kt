package com.nexora.core.repository

import com.nexora.core.domain.ClientFileGrant
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface ClientFileGrantRepository : JpaRepository<ClientFileGrant, UUID> {
    fun findByUserIdAndClientFileIdAndRevokedAtIsNull(userId: UUID, clientFileId: UUID): ClientFileGrant?
    fun findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(userId: UUID, tenantId: UUID, firmId: UUID): List<ClientFileGrant>
    /** All live grants of ONE user for ONE client file, tenant + firm scoped. */
    fun findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(
        userId: UUID, clientFileId: UUID, tenantId: UUID, firmId: UUID
    ): List<ClientFileGrant>
    fun findByClientFileIdAndTenantIdAndFirmId(clientFileId: UUID, tenantId: UUID, firmId: UUID): List<ClientFileGrant>
}
