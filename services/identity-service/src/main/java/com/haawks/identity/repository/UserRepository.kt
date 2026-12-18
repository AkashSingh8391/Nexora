package com.haawks.identity.repository

import com.haawks.identity.domain.Firm
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface UserRepository : JpaRepository<com.haawks.identity.domain.User, UUID> {

    fun findByTenantIdAndEmailAndDeletedAtIsNull(tenantId: UUID, email: String): com.haawks.identity.domain.User?

    fun findByEmailAndDeletedAtIsNull(email: String): com.haawks.identity.domain.User?
}
