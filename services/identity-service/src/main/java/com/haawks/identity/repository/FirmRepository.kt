package com.haawks.identity.repository

import com.haawks.identity.domain.Firm
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.*

interface FirmRepository : JpaRepository<Firm, UUID> {

    fun findByTenantIdAndNameAndDeletedAtIsNull(tenantId: UUID, name: String): Firm?

    @Query("SELECT f FROM Firm f WHERE f.tenantId = :tenantId AND f.deletedAt IS NULL")
    fun findAllActiveByTenant(@Param("tenantId") tenantId: UUID): List<Firm>
}
