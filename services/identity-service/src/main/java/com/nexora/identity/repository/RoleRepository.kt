package com.nexora.identity.repository

import com.nexora.identity.domain.Role
import org.springframework.data.jpa.repository.JpaRepository
import java.util.*

interface RoleRepository : JpaRepository<Role, UUID> {

    fun findByFirmIdAndNameAndIsSystemTrue(firmId: UUID, name: String): Role?

    fun findByFirmId(firmId: UUID): List<Role>

    fun findByIdAndFirmId(id: UUID, firmId: UUID): Role?
}
