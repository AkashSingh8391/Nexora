package com.haawks.core.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.UpdateTimestamp
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.*

/**
 * Read-model mirror of `tenant_common.clients` (V21). All CRUD for clients
 * goes through [com.haawks.core.service.ClientService] with JDBC; this
 * entity exists so the table participates in Hibernate's schema validation.
 *
 * `emails` is a Postgres TEXT[] column; Hibernate 6 maps it via
 * [SqlTypes.ARRAY] and the Postgres driver handles the JDBC array.
 * `metadata` is JSONB (a string to Hibernate, no SQL conversion needed).
 */
@Entity
@Table(schema = "tenant_common", name = "clients")
class Client(
    @Id
    val id: UUID,

    @Column(name = "tenant_id", nullable = false)
    val tenantId: UUID,

    @Column(name = "firm_id", nullable = false)
    val firmId: UUID,

    @Column(nullable = false, length = 255)
    var name: String,

    @Column(name = "client_type", nullable = false, length = 50)
    var clientType: String = "LIMITED_COMPANY",

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(
        name = "emails",
        nullable = false,
        columnDefinition = "TEXT[]"
    )
    var emails: Array<String> = emptyArray(),

    @Column(length = 30)
    var phone: String? = null,

    @Column(name = "address_line1", length = 255)
    var addressLine1: String? = null,

    @Column(length = 100)
    var city: String? = null,

    @Column(length = 20)
    var postcode: String? = null,

    @Column(length = 2)
    var country: String? = "GB",

    @Column
    var notes: String? = null,

    @Column(nullable = false, length = 50)
    var status: String = "ACTIVE",

    @Column(columnDefinition = "JSONB")
    var metadata: String? = null,

    @Column(name = "created_by")
    var createdBy: UUID? = null,

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Instant = Instant.now(),

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now(),

    @Column(name = "deleted_at")
    var deletedAt: Instant? = null
) {
    constructor() : this(UUID(0, 0), UUID(0, 0), UUID(0, 0), "")
}
