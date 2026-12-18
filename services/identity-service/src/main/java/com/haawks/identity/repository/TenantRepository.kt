package com.haawks.identity.repository

import com.haawks.identity.domain.Tenant
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface TenantRepository : JpaRepository<Tenant, UUID> {
}
