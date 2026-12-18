package com.haawks.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "user_devices")
class UserDevice(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false)
    val firmId: UUID,

    @Column(nullable = false)
    val userId: UUID,

    @Column(nullable = false, length = 255)
    var deviceName: String,

    @Column(nullable = false, length = 50)
    var deviceType: String = "browser",

    @Column(nullable = false)
    var lastUsedAt: Instant = Instant.now(),

    @Column
    var revokedAt: Instant? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now()
) {
    constructor() : this(tenantId = UUID(0, 0), firmId = UUID(0, 0), userId = UUID(0, 0), deviceName = "")
}
