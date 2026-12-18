package com.haawks.identity.domain

import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(schema = "tenant_common", name = "users")
class User(
    @Id
    val id: UUID = UUID.randomUUID(),

    @Column(nullable = false)
    val tenantId: UUID,

    @Column(nullable = false)
    val firmId: UUID,

    @Column(nullable = false, length = 255)
    var email: String,

    @Column(nullable = false)
    var emailVerified: Boolean = false,

    @Column(length = 255)
    var passwordHash: String? = null,

    @Column(length = 100)
    var firstName: String? = null,

    @Column(length = 100)
    var lastName: String? = null,

    @Column
    var roleId: UUID? = null,

    @Column(length = 50, nullable = false)
    var status: String = "PENDING",

    @Column
    var lastLoginAt: Instant? = null,

    @Column(nullable = false)
    val createdAt: Instant = Instant.now(),

    @Column(nullable = false)
    var updatedAt: Instant = Instant.now(),

    @Column
    var deletedAt: Instant? = null,

    @Column(length = 255)
    var mfaSecret: String? = null,

    @Column(nullable = false)
    var mfaEnabled: Boolean = false,

    /** §120 auto-lock timer: idle minutes before the client must re-authenticate. 0 = off. */
    @Column(nullable = false)
    var autoLockMinutes: Int = 0,

    /** Dev-only temp-password onboarding: forces password change after first login. */
    @Column(nullable = false)
    var mustChangePassword: Boolean = false,

    /** Dev-only: BCrypt hash of the temporary password issued by Firm Admin. */
    @Column(length = 255)
    var tempPasswordHash: String? = null
) {
    constructor() : this(tenantId = UUID(0, 0), firmId = UUID(0, 0), email = "")
}
