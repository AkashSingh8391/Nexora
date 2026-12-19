package com.nexora.core.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "work_group_members")
class WorkGroupMember(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false)
    val firmId: UUID,

    @Column(nullable = false)
    val workGroupId: UUID,

    @Column(nullable = false)
    val userId: UUID,

    @Column
    var clientFileId: UUID? = null,

    @Column(nullable = false, length = 50)
    var permission: String = "read",

    @Column(nullable = false)
    val joinedAt: Instant = Instant.now(),

    @Column(nullable = false)
    val createdAt: Instant = Instant.now()
) {
    constructor() : this(tenantId = UUID(0, 0), firmId = UUID(0, 0), workGroupId = UUID(0, 0), userId = UUID(0, 0))
}
