package com.haawks.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "sessions")
data class Session(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val userId: UUID,

    @Column(nullable = false, length = 255)
    val tokenHash: String,

    @Column(length = 45)
    val ipAddress: String? = null,

    @Column(length = 1024)
    val userAgent: String? = null,

    @Column(nullable = false)
    val expiresAt: Instant,

    @Column
    var revokedAt: Instant? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now()
) {
    constructor() : this(userId = UUID(0, 0), tokenHash = "", expiresAt = Instant.EPOCH)
}
