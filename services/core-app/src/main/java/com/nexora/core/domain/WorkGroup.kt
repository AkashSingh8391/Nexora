package com.nexora.core.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "work_groups")
class WorkGroup(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false)
    val firmId: UUID,

    @Column(nullable = false, length = 255)
    var name: String,

    @Column
    var description: String? = null,

    @Column
    var clientId: UUID? = null,

    @Column(nullable = false, length = 50)
    var status: String = "ACTIVE",

    @Column
    var createdBy: UUID? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(nullable = false)
    var updatedAt: Instant = Instant.now(),

    @Column
    var deletedAt: Instant? = null,

    @Column
    var archivedAt: Instant? = null
) {
    constructor() : this(tenantId = UUID(0, 0), firmId = UUID(0, 0), name = "")
}
