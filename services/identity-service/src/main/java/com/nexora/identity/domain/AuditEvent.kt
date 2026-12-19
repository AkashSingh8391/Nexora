package com.nexora.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "audit_events")
data class AuditEvent(
    @Id
    val id: UUID = UUID.randomUUID(),

    // Nullable: pre-tenant security events (e.g. OTP before any firm exists)
    // self-seal with a genesis hash but no tenant link (V4 made the columns nullable).
    @Column
    val tenantId: UUID? = null,

    @Column
    val firmId: UUID? = null,

    @Column
    val actorUserId: UUID? = null,

    @Column(nullable = false, length = 50)
    val actorType: String = "USER",

    @Column(nullable = false, length = 100)
    val action: String,

    @Column(nullable = false, length = 100)
    val resourceType: String,

    @Column
    val resourceId: UUID? = null,

    @Column(length = 45)
    val ipAddress: String? = null,

    @Column(length = 1024)
    val userAgent: String? = null,

    // TEXT, not JSONB: the tamper-evident hash covers the stored bytes verbatim,
    // and JSONB re-rendering would break verify-after-persist (V6).
    @Column(length = 1024)
    val details: String = "{}",

    @Column(nullable = false)
    val occurredAt: Instant = Instant.now(),

    // ── Tamper-evidence chain (V4). Legacy rows keep these NULL. ─────────
    @Column
    var chainSeq: Long? = null,

    @Column(length = 64)
    var previousHash: String? = null,

    @Column(length = 64)
    var eventHash: String? = null
) {
    constructor() : this(action = "", resourceType = "")
}
