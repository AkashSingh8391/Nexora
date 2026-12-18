package com.haawks.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.core.dto.AddMemberRequest
import com.haawks.core.dto.CreateRoleRequest
import com.haawks.core.dto.MemberResponse
import com.haawks.core.dto.RoleResponse
import org.mindrot.jbcrypt.BCrypt
import com.haawks.shared.tenant.TenantContext
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Team / role-identification for a firm: list members, list/assign roles,
 * add a member, create a custom role. All data is scoped to the requesting
 * tenant (reads) and firm (writes) from TenantContext — one firm can never
 * see or manage another firm's people.
 *
 * Role model note: `tenant_common.roles` has NO tenant_id column; isolation
 * flows through `firm_id` (FK) + RLS. identity-service's login resolves the
 * role via `findByIdAndFirmId`, so a user's role MUST belong to the user's
 * own firm — which is why the standard role catalog is provisioned lazily
 * per firm below (mirrors ensureTenant() at registration).
 */
@Service
class TeamService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val audit: AuditRecorder,
    private val outbox: com.haawks.core.email.OutboxEventStore,
    private val invitationService: InvitationService,
    private val emailProps: com.haawks.core.email.EmailProperties,
    private val redis: org.springframework.data.redis.core.StringRedisTemplate
) {

    private val objectMapper = jacksonObjectMapper()

    /** The requesting user (set by AuthInterceptor from the JWT / X-User-ID). */
    private fun actingUser(): String? {
        val attrs = org.springframework.web.context.request.RequestContextHolder
            .getRequestAttributes()
            as? org.springframework.web.context.request.ServletRequestAttributes
            ?: return null
        val attr = attrs.request.getAttribute("X-User-ID") as? String
        return if (attr != null && attr.isNotBlank()) attr else null
    }

    private val ZERO = UUID(0, 0)

    /**
     * Standard catalog, seeded into every firm on first team access.
     *
     * §405: "Staff start with no client-file grant" — the STAFF role carries
     * the capability permissions (client_file:read/preview/download/write,
     * task:read, ...) but NO object-level grants, so
     * `ClientFileService.list()` returns an empty set until a Firm Admin
     * grants a file (directly or via a Work Group membership). The write
     * capability (V30) is per-client: the firm's grant on a specific client
     * file decides whether that staff member may read or write THAT client's
     * documents — a `read` grant is read-only, a `write` grant unlocks the
     * full document ops. FIRM_ADMIN ("*" → wildcards every capability) is
     * exempt from object-level checks by construction.
     */
    // Security-audit ISSUE 3: the controllers enforce the `client_file:*` /
    // `clients:*` / `user:manage` vocabulary (RBACInterceptor), but this
    // catalog seeded the legacy PRD words (`files:read`, `documents:read`)
    // that no endpoint checks — so PARTNER/ACCOUNTANT/CLIENT/READ_ONLY
    // could never preview/download client-file documents even when granted.
    // The legacy strings are KEPT (PRD wording, harmless, forward
    // compatibility) and the enforced vocabulary is ADDED per role,
    // least-privilege: no `*` for anyone but FIRM_ADMIN, no `clients:manage`
    // (lifecycle) beyond what the role model says, and SYSTEM_ADMIN keeps
    // only `platform:*` (RBACService's platform: guard blocks `*` leakage).
    private val CATALOG = standardRoleCatalog

    private fun tenant(): UUID =
        UUID.fromString(TenantContext.tenantId() ?: throw IllegalStateException("Missing tenant context"))

    private fun firmOrNull(): UUID =
        TenantContext.firmId()?.let { UUID.fromString(it) } ?: ZERO

    /** Writes to users/roles require a real firm (both tables NOT NULL firm_id + FK). */
    private fun requireFirm(): UUID {
        val f = firmOrNull()
        if (f == ZERO) throw IllegalArgumentException("Missing firm context; cannot manage team members")
        return f
    }

    private fun ensureRoleCatalog(firmId: UUID) {
        for ((name, perms) in CATALOG) {
            jdbc.update(
                """
                INSERT INTO tenant_common.roles (id, firm_id, name, description, permissions, is_system)
                VALUES (gen_random_uuid(), :firmId, :name, NULL, :perms::jsonb, TRUE)
                ON CONFLICT (firm_id, name) DO NOTHING
                """.trimIndent(),
                mapOf("firmId" to firmId, "name" to name, "perms" to objectMapper.writeValueAsString(perms))
            )
        }
    }

    // ── Members ─────────────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    fun members(): List<MemberResponse> {
        val t = tenant()
        return jdbc.query(
            """
            SELECT u.id, u.email, u.first_name, u.last_name, u.status,
                   u.role_id, r.name AS role_name, u.last_login_at,
                   (u.password_hash IS NOT NULL) AS has_password
            FROM tenant_common.users u
            LEFT JOIN tenant_common.roles r ON r.id = u.role_id
            WHERE u.tenant_id = :tenantId AND u.deleted_at IS NULL
            ORDER BY u.created_at ASC
            """.trimIndent(),
            mapOf("tenantId" to t)
        ) { rs, _ ->
            MemberResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                email = rs.getString("email"),
                firstName = rs.getString("first_name"),
                lastName = rs.getString("last_name"),
                status = rs.getString("status") ?: "PENDING",
                roleId = rs.getObject("role_id")?.let { (it as UUID).toString() },
                roleName = rs.getString("role_name"),
                lastLoginAt = rs.getTimestamp("last_login_at")?.toInstant()?.toString(),
                hasPassword = rs.getBoolean("has_password")
            )
        }
    }

    /**
     * Invited-member hand-off: set a member's first password (admin action,
     * user:manage-gated at the controller). The user signs in with it and
     * then manages their own via the self-service change endpoint.
     */
    @Transactional
    fun setMemberPassword(userId: String, newPassword: String) {
        val t = tenant()
        val uid = UUID.fromString(userId)

        val userInTenant = jdbc.query(
            "SELECT 1 FROM tenant_common.users WHERE id = :id AND tenant_id = :t AND deleted_at IS NULL",
            mapOf("id" to uid, "t" to t)
        ) { _, _ -> 1 }
        if (userInTenant.isEmpty()) throw NoSuchElementException("User not found in this firm: $userId")

        jdbc.update(
            "UPDATE tenant_common.users SET password_hash = :hash, updated_at = NOW() WHERE id = :id AND tenant_id = :t",
            mapOf("hash" to BCrypt.hashpw(newPassword, BCrypt.gensalt(10)), "id" to uid, "t" to t)
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_PASSWORD_SET,
            resourceType = "user",
            details = mapOf("target_user_id" to uid.toString()),
            actorUserId = actingUser(),
            resourceId = uid.toString()
        )
    }

    @Transactional
    fun addMember(req: AddMemberRequest): MemberResponse {
        val t = tenant()
        val firmId = requireFirm()
        ensureRoleCatalog(firmId)
        val emailLower = req.email.lowercase()

        // 1. Same-firm duplicate: exact email already exists in this firm.
        val sameFirmExists = jdbc.query(
            "SELECT 1 FROM tenant_common.users WHERE tenant_id = :t AND firm_id = :firmId AND email = :email AND deleted_at IS NULL",
            mapOf("t" to t, "firmId" to firmId, "email" to emailLower)
        ) { _, _ -> 1 }
        if (sameFirmExists.isNotEmpty()) {
            throw IllegalArgumentException("User already exists in this firm: ${req.email}")
        }

        // 2. Cross-firm duplicate: same global email exists in another firm.
        // Always surface this as an error so the UI can show the correct
        // message (active/approved vs not-yet-approved).
        val otherFirmUser = jdbc.query(
            "SELECT id, status FROM tenant_common.users " +
                "WHERE tenant_id = :t AND email = :email AND firm_id != :firmId AND deleted_at IS NULL " +
                "LIMIT 1",
            mapOf("t" to t, "firmId" to firmId, "email" to emailLower)
        ) { rs, _ ->
            mapOf(
                "id" to rs.getString("id"),
                "status" to rs.getString("status")
            )
        }.firstOrNull()

        if (otherFirmUser != null) {
            val status = otherFirmUser["status"] ?: "UNKNOWN"
            when (status) {
                "ACTIVE" -> throw IllegalArgumentException(
                    "User already exists in another firm with active account: ${req.email}"
                )
                "PENDING_APPROVAL" -> throw IllegalArgumentException(
                    "User already exists in another firm and is awaiting approval: ${req.email}"
                )
                "REJECTED" -> throw IllegalArgumentException(
                    "User previously rejected in another firm: ${req.email}"
                )
                else -> throw IllegalArgumentException(
                    "User already exists in another firm with status: $status: ${req.email}"
                )
            }
        }

        // Fetch the role + firm display names for the invitation email (both
        // scoped to the current tenant/firm by RLS — a foreign-firm role id
        // finds nothing here and fails the "Role not found" guard below).
        val roleRows = jdbc.query(
            "SELECT r.name, f.name AS firm_name FROM tenant_common.roles r " +
                "JOIN tenant_common.firms f ON f.id = r.firm_id " +
                "WHERE r.id = :roleId AND r.firm_id = :firmId",
            mapOf("roleId" to UUID.fromString(req.roleId), "firmId" to firmId)
        ) { rs, _ ->
            mapOf("role" to rs.getString("name"), "firm" to rs.getString("firm_name"))
        }
        if (roleRows.isEmpty()) throw IllegalArgumentException("Role not found in this firm")
        val roleInfo = roleRows.first()

        val id = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO tenant_common.users
              (id, tenant_id, firm_id, email, email_verified, first_name, last_name, role_id, status)
            VALUES (:id, :t, :firmId, :email, FALSE, :firstName, :lastName, :roleId, 'PENDING_APPROVAL')
            """.trimIndent(),
            mapOf(
                "id" to id,
                "t" to t,
                "firmId" to firmId,
                "email" to req.email.lowercase(),
                "firstName" to req.firstName,
                "lastName" to req.lastName,
                "roleId" to UUID.fromString(req.roleId)
            )
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_MEMBER_ADDED,
            resourceType = "user",
            details = mapOf("email" to req.email, "role_id" to req.roleId),
            actorUserId = actingUser(),
            resourceId = id.toString()
        )
        // Dev-only temporary password onboarding: skip the invitation token
        // and email here. approveMember() will generate the temp password and
        // send a dedicated onboarding email (with the plaintext credential).
        if (!emailProps.dev.tempPasswordEnabled) {
            val tokenInfo = invitationService.createTokenForUser(id)
            outbox.insertInvitation(
                userId = id,
                toEmail = req.email.lowercase(),
                staffName = req.firstName,
                firmName = roleInfo["firm"] ?: "your firm",
                roleName = roleInfo["role"] ?: "Staff",
                invitationToken = tokenInfo.rawToken
            )
        }
        return members().first { it.id == id.toString() }
    }

    /**
     * Firm-admin approval of a pending member (§13.3: invitations are
     * tracked and the Firm Admin decides when a member joins). Flips
     * PENDING_APPROVAL → ACTIVE so the member is usable immediately (the
     * email-verification step is a later-phase addition; until then the
     * member signs in via the login-code / first-password hand-off).
     * Re-queues the invitation email when the earlier one was already
     * delivered, so the member gets a fresh "you're approved" nudge with
     * the sign-in CTA.
     */
    @Transactional
    fun approveMember(userId: String): MemberResponse {
        val t = tenant()
        val uid = UUID.fromString(userId)

        val current = jdbc.query(
            "SELECT u.status FROM tenant_common.users u WHERE u.id = :id AND u.tenant_id = :t AND u.deleted_at IS NULL",
            mapOf("id" to uid, "t" to t)
        ) { rs, _ -> rs.getString("status") }.firstOrNull()
            ?: throw NoSuchElementException("User not found in this firm: $userId")
        if (current != "PENDING_APPROVAL")
            throw IllegalStateException("Member is not awaiting approval (status: $current)")

        jdbc.update(
            "UPDATE tenant_common.users SET status = 'ACTIVE', updated_at = NOW() WHERE id = :id AND tenant_id = :t",
            mapOf("id" to uid, "t" to t)
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_MEMBER_APPROVED,
            resourceType = "user",
            details = mapOf("target_user_id" to uid.toString()),
            actorUserId = actingUser(),
            resourceId = uid.toString()
        )

        // Re-send the invitation email (idempotent per member: if a live
        // outbox event is still undispatched it is reused, not duplicated).
        val info = jdbc.query(
            """
            SELECT u.email, u.first_name, u.must_change_password, u.temp_password_hash,
                   u.firm_id, u.role_id,
                   f.name AS firm_name, r.name AS role_name
            FROM tenant_common.users u
            LEFT JOIN tenant_common.firms f ON f.id = u.firm_id
            LEFT JOIN tenant_common.roles r ON r.id = u.role_id
            WHERE u.id = :id AND u.tenant_id = :t
            """,
            mapOf("id" to uid, "t" to t)
        ) { rs, _ ->
            mapOf(
                "email" to rs.getString("email") as Comparable<*>,
                "first_name" to rs.getString("first_name") as Comparable<*>?,
                "must_change_password" to rs.getBoolean("must_change_password"),
                "temp_password_hash" to rs.getString("temp_password_hash") as Comparable<*>?,
                "firm_id" to rs.getObject("firm_id", UUID::class.java).toString(),
                "role_id" to rs.getObject("role_id", UUID::class.java)?.toString(),
                "firm_name" to rs.getString("firm_name") as Comparable<*>?,
                "role_name" to rs.getString("role_name") as Comparable<*>?
            )
        }.firstOrNull()

        if (info != null) {
            val emailAddress = info["email"] as String
            val staffName = info["first_name"] as String?
            val firmName = (info["firm_name"] as String?) ?: "your firm"
            val roleName = (info["role_name"] as String?) ?: "Staff"

            // Dev-only temporary password onboarding: generate a temp password
            // for the member, store BCrypt hash in PostgreSQL AND in Redis (with
            // the full onboarding context), then email the plaintext credential.
            if (emailProps.dev.tempPasswordEnabled) {
                val rawTempPassword = generateTempPassword()
                val tempHash = BCrypt.hashpw(rawTempPassword, BCrypt.gensalt(12))

                // Collect onboarding context for Redis (keyed by userId so the
                // login path in identity-service can look it up without a DB join).
                val onboardingRecord = objectMapper.writeValueAsString(
                    mapOf(
                        "email" to emailAddress,
                        "userId" to uid.toString(),
                        "tenantId" to t,
                        "firmId" to info["firm_id"],
                        "roleId" to info["role_id"],
                        "roleName" to roleName,
                        "mustChangePassword" to true,
                        "tempPasswordHash" to tempHash
                    )
                )
                redis.opsForValue().set(
                    "identity:temp-password:$uid",
                    onboardingRecord
                )

                jdbc.update(
                    "UPDATE tenant_common.users SET temp_password_hash = :hash, must_change_password = TRUE WHERE id = :id AND tenant_id = :t",
                    mapOf("hash" to tempHash, "id" to uid, "t" to t)
                )
                outbox.insertTemporaryPassword(
                    userId = uid,
                    toEmail = emailAddress,
                    staffName = staffName,
                    firmName = firmName,
                    roleName = roleName,
                    temporaryPassword = rawTempPassword
                )
            } else {
                // Production path: existing invitation-token flow.
                outbox.insertInvitation(
                    userId = uid,
                    toEmail = emailAddress,
                    staffName = staffName,
                    firmName = firmName,
                    roleName = roleName
                )
            }
        }
        return members().first { it.id == uid.toString() }
    }

    /** Generate a 12-character alphanumeric temporary password. */
    private fun generateTempPassword(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#$%"
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.map { chars[Math.abs(it.toInt()) % chars.length] }.joinToString("").take(12)
    }

    /**
     * Firm-admin rejection of a pending member: revokes the invitation by
     * moving the PENDING_APPROVAL row to REJECTED (MVP §5.3 "invitations
     * are revocable"). The row stays visible in the firm's member list as
     * REJECTED (audit/traceability), and the identity service refuses any
     * sign-in path for REJECTED users. Sealed into the audit chain with
     * the reason.
     */
    @Transactional
    fun rejectMember(userId: String, reason: String? = null) {
        val t = tenant()
        val uid = UUID.fromString(userId)

        val current = jdbc.query(
            "SELECT u.status FROM tenant_common.users u WHERE u.id = :id AND u.tenant_id = :t AND u.deleted_at IS NULL",
            mapOf("id" to uid, "t" to t)
        ) { rs, _ -> rs.getString("status") }.firstOrNull()
            ?: throw NoSuchElementException("User not found in this firm: $userId")
        if (current != "PENDING_APPROVAL")
            throw IllegalStateException("Member is not awaiting approval (status: $current)")

        jdbc.update(
            "UPDATE tenant_common.users SET status = 'REJECTED', updated_at = NOW() WHERE id = :id AND tenant_id = :t",
            mapOf("id" to uid, "t" to t)
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_MEMBER_REJECTED,
            resourceType = "user",
            details = mapOf("target_user_id" to uid.toString(), "reason" to (reason ?: "")),
            actorUserId = actingUser(),
            resourceId = uid.toString()
        )
    }

    /**
     * Deactivate (suspend) a team member — leaver workflow (§7 "leaver
     * deactivation", §19.2 "suspension/reinstatement"). The status is read
     * by `ClientFileGrantService.hasAccess`, so a SUSPENDED member loses file
     * and grant access immediately, not just at their next login.
     */
    @Transactional
    fun deactivateMember(userId: String, reason: String? = null) {
        val t = tenant()
        val uid = UUID.fromString(userId)

        val userInTenant = jdbc.query(
            "SELECT u.status FROM tenant_common.users u WHERE u.id = :id AND u.tenant_id = :t AND u.deleted_at IS NULL",
            mapOf("id" to uid, "t" to t)
        ) { rs, _ -> rs.getString("status") }
        if (userInTenant.isEmpty()) throw NoSuchElementException("User not found in this firm: $userId")
        if (userInTenant.first() == "SUSPENDED") throw IllegalStateException("Member is already deactivated")

        jdbc.update(
            "UPDATE tenant_common.users SET status = 'SUSPENDED', updated_at = NOW() WHERE id = :id AND tenant_id = :t",
            mapOf("id" to uid, "t" to t)
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_MEMBER_DEACTIVATED,
            resourceType = "user",
            details = mapOf("target_user_id" to uid.toString(), "reason" to (reason ?: "")),
            actorUserId = actingUser(),
            resourceId = uid.toString()
        )
    }

    /** Reinstated a previously deactivated (SUSPENDED) member back to ACTIVE. */
    @Transactional
    fun reinstateMember(userId: String) {
        val t = tenant()
        val uid = UUID.fromString(userId)

        val userInTenant = jdbc.query(
            "SELECT u.status FROM tenant_common.users u WHERE u.id = :id AND u.tenant_id = :t AND u.deleted_at IS NULL",
            mapOf("id" to uid, "t" to t)
        ) { rs, _ -> rs.getString("status") }
        if (userInTenant.isEmpty()) throw NoSuchElementException("User not found in this firm: $userId")
        if (userInTenant.first() != "SUSPENDED") throw IllegalStateException("Member is not deactivated")

        jdbc.update(
            "UPDATE tenant_common.users SET status = 'ACTIVE', updated_at = NOW() WHERE id = :id AND tenant_id = :t",
            mapOf("id" to uid, "t" to t)
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_MEMBER_REINSTATED,
            resourceType = "user",
            details = mapOf("target_user_id" to uid.toString()),
            actorUserId = actingUser(),
            resourceId = uid.toString()
        )
    }

    @Transactional
    fun assignRole(userId: String, req: com.haawks.core.dto.ReassignRoleRequest): MemberResponse {
        val t = tenant()
        val uid = UUID.fromString(userId)
        val roleId = UUID.fromString(req.roleId)

        val userInTenant = jdbc.query(
            "SELECT 1 FROM tenant_common.users WHERE id = :id AND tenant_id = :t AND deleted_at IS NULL",
            mapOf("id" to uid, "t" to t)
        ) { _, _ -> 1 }
        if (userInTenant.isEmpty()) throw NoSuchElementException("User not found in this firm: $userId")

        val roleInFirm = jdbc.query(
            "SELECT 1 FROM tenant_common.roles WHERE id = :id AND firm_id = :firmId",
            mapOf("id" to roleId, "firmId" to requireFirm())
        ) { _, _ -> 1 }
        if (roleInFirm.isEmpty()) throw IllegalArgumentException("Role not found in this firm")

        val prevRole = jdbc.query(
            "SELECT COALESCE(role_id::text, '') FROM tenant_common.users WHERE id = :id AND tenant_id = :t",
            mapOf("id" to uid, "t" to t)
        ) { rs, _ -> rs.getString(1) }.firstOrNull()

        jdbc.update(
            "UPDATE tenant_common.users SET role_id = :roleId, updated_at = NOW() WHERE id = :id AND tenant_id = :t",
            mapOf("roleId" to roleId, "id" to uid, "t" to t)
        )
        audit.record(
            action = AuditRecorder.Actions.TEAM_ROLE_CHANGED,
            resourceType = "user",
            details = mapOf("from" to (prevRole?.takeIf { it.isNotBlank() }), "to" to req.roleId),
            actorUserId = actingUser(),
            resourceId = uid.toString()
        )
        return members().first { it.id == uid.toString() }
    }

    // ── Roles ────────────────────────────────────────────────────────────────
    @Transactional
    fun roles(): List<RoleResponse> {
        val firmId = requireFirm()
        ensureRoleCatalog(firmId)
        return jdbc.query(
            """
            SELECT id, name, description, permissions, is_system
            FROM tenant_common.roles
            WHERE firm_id = :firmId
            ORDER BY is_system DESC, name ASC
            """.trimIndent(),
            mapOf("firmId" to firmId)
        ) { rs, _ ->
            val permsRaw = rs.getString("permissions") ?: "[]"
            val perms = try {
                @Suppress("UNCHECKED_CAST")
                objectMapper.readValue(permsRaw, List::class.java) as? List<String> ?: emptyList()
            } catch (e: Exception) {
                emptyList()
            }
            RoleResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                name = rs.getString("name"),
                description = rs.getString("description"),
                permissions = perms,
                isSystem = rs.getBoolean("is_system")
            )
        }
    }

    @Transactional
    fun createRole(req: CreateRoleRequest): RoleResponse {
        val firmId = requireFirm()
        ensureRoleCatalog(firmId)
        val id = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO tenant_common.roles
              (id, firm_id, name, description, permissions, is_system)
            VALUES (:id, :firmId, :name, :desc, :perms::jsonb, FALSE)
            ON CONFLICT (firm_id, name) DO NOTHING
            """.trimIndent(),
            mapOf(
                "id" to id,
                "firmId" to firmId,
                "name" to req.name,
                "desc" to req.description,
                "perms" to objectMapper.writeValueAsString(req.permissions)
            )
        )
        return roles().first { it.name == req.name }
    }
}

/**
 * Security-audit ISSUE 3 — the documented role→permission matrix, top-level
 * so it is directly testable (TeamService's private copy points at this).
 *
 * The enforced vocabulary is the one the controllers gate on
 * (`client_file:*` / `clients:*` / `user:manage` / `client_file:download`
 * ...); the legacy PRD strings (`files:read`, `documents:read`) stay for
 * forward compatibility. Least-privilege invariants pinned by
 * TeamServiceRoleMatrixTest:
 *  - only FIRM_ADMIN holds `*`
 *  - no non-admin role holds `clients:manage` or `user:manage`
 *  - write-capable roles (STAFF/PARTNER/ACCOUNTANT) carry client_file:write
 *  - read-only roles (CLIENT/READ_ONLY) never carry
 *    client_file:write or clients:write
 *
 * STAFF carries `client_file:write` (V30, Sprint 3 "staff can access and
 * manage client documents"): the firm's per-client-file grant is what
 * decides whether a staff member may read or write a SPECIFIC client's
 * documents. A `read` grant ⇒ read/preview/download on that file; a
 * `write` grant ⇒ every document op on that file. The object-grant tier
 * (`ClientFileGrantService.hasAccess` / `ClientFileService.enforceObjectGrant`)
 * still scopes every operation to the files the member holds a grant on,
 * and `clients:read`/`clients:write` stay off the role — staff never see
 * the firm's client catalog, only their authorized clients (`/my-clients`).
 */
val standardRoleCatalog: Map<String, List<String>> = mapOf(
    "FIRM_ADMIN" to listOf("*"),
    "STAFF" to listOf(
        "client_file:read", "client_file:preview", "client_file:download", "client_file:write",
        "task:read", "task:write", "work_group:read"
    ),
    "PARTNER" to listOf(
        "files:read", "files:write",
        "client_file:read", "client_file:preview", "client_file:download", "client_file:write",
        "clients:read", "clients:write",
        "reports:read"
    ),
    "ACCOUNTANT" to listOf(
        "files:read", "files:write",
        "client_file:read", "client_file:preview", "client_file:download", "client_file:write",
        "clients:read",
        "reports:read"
    ),
    "CLIENT" to listOf(
        "files:read", "documents:read",
        "client_file:read", "client_file:preview", "client_file:download"
    ),
    "READ_ONLY" to listOf(
        "files:read", "clients:read",
        "client_file:read", "client_file:preview", "client_file:download"
    )
)
