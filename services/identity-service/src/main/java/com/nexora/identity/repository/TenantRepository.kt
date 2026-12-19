package com.nexora.identity.repository

import com.nexora.identity.domain.Tenant
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface TenantRepository : JpaRepository<Tenant, UUID> {
}
