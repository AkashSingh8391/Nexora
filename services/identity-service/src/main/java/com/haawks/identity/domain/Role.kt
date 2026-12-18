package com.haawks.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "roles")
class Role(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val firmId: UUID,

    @Column(nullable = false, length = 100)
    val name: String,

    @Column(length = 255)
    val description: String? = null,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    val permissions: String = "[]",

    @Column(nullable = false)
    val isSystem: Boolean = false,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now()
) {
    constructor() : this(firmId = UUID(0, 0), name = "")
}
