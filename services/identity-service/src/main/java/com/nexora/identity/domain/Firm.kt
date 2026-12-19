package com.nexora.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "firms")
class Firm(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false, length = 255)
    var name: String,

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    var onboardingProfile: Map<String, String>? = null,

    @Column(length = 50)
    var companyNumber: String? = null,

    @Column(length = 100)
    var city: String? = null,

    @Column(length = 20)
    var postcode: String? = null,

    @Column(length = 2)
    var country: String = "GB",

    @Column(length = 255)
    var email: String? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(nullable = false)
    var updatedAt: Instant = Instant.now(),

    @Column
    var deletedAt: Instant? = null
) {
    constructor() : this(tenantId = UUID(0, 0), name = "")
}
