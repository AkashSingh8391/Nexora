package com.nexora.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "public", name = "tenants")
class Tenant(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false, length = 100, unique = true)
    val schemaName: String,

    @Column(nullable = false, length = 255)
    val firmName: String,

    @Column(length = 50)
    val firmNumber: String? = null,

    @Column(length = 50, nullable = false)
    val practiceStatus: String = "ACTIVE",

    @Column(length = 50, nullable = false)
    val planTier: String = "STARTER",

    @Column(nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(nullable = false)
    val updatedAt: Instant = Instant.now(),

    @Column
    val createdBy: UUID? = null,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column
    val settings: String = "{}"
) {
    constructor() : this(schemaName = "", firmName = "")
}
