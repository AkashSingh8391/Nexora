package com.nexora.identity.repository

import com.nexora.identity.domain.Firm
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface UserRepository : JpaRepository<com.nexora.identity.domain.User, UUID> {

    fun findByTenantIdAndEmailAndDeletedAtIsNull(tenantId: UUID, email: String): com.nexora.identity.domain.User?

    fun findByEmailAndDeletedAtIsNull(email: String): com.nexora.identity.domain.User?
}
