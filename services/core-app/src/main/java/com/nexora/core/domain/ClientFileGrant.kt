package com.nexora.core.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "client_file_grants")
class ClientFileGrant(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false)
    val firmId: UUID,

    @Column(nullable = false)
    val userId: UUID,

    @Column(nullable = false)
    val clientFileId: UUID,

    @Column(nullable = false, length = 50)
    var permission: String = "read",

    @Column
    var grantedBy: UUID? = null,

    @Column(nullable = false)
    val grantedAt: Instant = Instant.now(),

    @Column
    var expiresAt: Instant? = null,

    @Column
    var revokedAt: Instant? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now()
) {
    constructor() : this(tenantId = UUID(0, 0), firmId = UUID(0, 0), userId = UUID(0, 0), clientFileId = UUID(0, 0))
}
