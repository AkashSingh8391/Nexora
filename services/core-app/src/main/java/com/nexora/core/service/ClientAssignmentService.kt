package com.nexora.core.service

import com.nexora.core.dto.AssignedClientResponse
import com.nexora.core.dto.AssignClientRequest
import com.nexora.core.dto.ClientAssignmentResponse
import com.nexora.shared.tenant.TenantContext
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/**
 * Phase 6: staff / partner assignment on clients.
 *
 * An "assignment" is the existing object-level grant model applied to the
 * client's DEDICATED client file: assigning a user means writing a
 * `client_file_grants` row (permission = 'write' — §406 "a group grant
 * controls access": write implies read on that client's documents), and
 * un-assigning means revoking it. No new table, no new roles, no
 * WorkGroup duplication (the existing work-group mechanism stays untouched
 * and continues to grant access in parallel; `hasAccess` already combines
 * both).
 *
 * Tenant isolation: every lookup is scoped to the caller's tenant + firm.
 */
@Service
class ClientAssignmentService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val clientFileService: ClientFileService,
    private val grantService: ClientFileGrantService,
    private val audit: AuditRecorder
) {

    // Roles eligible to hold a client assignment — the firm's operating
    // staff and partner roles from the existing role catalog (V1/V8).
    // FIRM_ADMIN/ADMIN carry "*" and never need an assignment; the CLIENT
    // portal and READ_ONLY roles must not receive client-file write access.
    private val eligibleRoles = setOf("STAFF", "PARTNER", "ACCOUNTANT")

    data class UserCheck(
        val userId: UUID,
        val name: String?,
        val role: String,
        val rolePermissions: List<String>,
        val status: String
    )

    /**
     * Load a user scoped to this tenant + firm (reqs 2, 10). Returns null
     * when the id is unknown OR belongs to another tenant/firm — a
     * cross-firm id is indistinguishable from a missing one (404, no
     * existence leak).
     */
    private fun loadUser(userId: UUID): UserCheck? {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        return jdbc.query(
            """
            SELECT u.id,
                   COALESCE(u.first_name || ' ' || u.last_name, '') AS user_name,
                   COALESCE(r.name, 'NONE') AS role_name,
                   COALESCE(r.permissions, '[]'::jsonb) AS role_permissions,
                   u.status
            FROM tenant_common.users u
            LEFT JOIN tenant_common.roles r ON r.id = u.role_id AND r.firm_id = u.firm_id
            WHERE u.id = :uid AND u.tenant_id = :tid AND u.firm_id = :fid AND u.deleted_at IS NULL
            """.trimIndent(),
            mapOf("uid" to userId, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            UserCheck(
                userId = rs.getObject("id", UUID::class.java),
                name = (rs.getString("user_name") ?: "").takeIf { it.isNotBlank() },
                role = rs.getString("role_name") ?: "NONE",
                rolePermissions = parsePermissions(rs.getString("role_permissions")),
                status = rs.getString("status") ?: ""
            )
        }.firstOrNull()
    }

    private fun parsePermissions(json: String): List<String> =
        try {
            com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().readValue(
                json,
                com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
                    .typeFactory.constructCollectionType(List::class.java, String::class.java)
            )
        } catch (e: Exception) {
            emptyList()
        }

    /**
     * Requirement 3: eligible via the existing RBAC role definitions — the
     * firm's STAFF/PARTNER/ACCOUNTANT roles, or any role carrying
     * `client_file:read` (partners "follow existing permission rules").
     *
     * Cross-tenant IDOR note (audit ISSUE 1): every one of [assign],
     * [list] and [unassign] calls [ClientFileService.dedicatedFileIdFor]
     * BEFORE any grant write/read; that method verifies the client exists
     * in THIS tenant + firm and 404s otherwise, so a foreign client id can
     * never steer a grant operation at another firm's file.
     */
    private fun isEligible(user: UserCheck): Boolean =
        user.role in eligibleRoles || user.rolePermissions.any { it == "*" || it.startsWith("client_file:") }

    // ── Assign ───────────────────────────────────────────────────────────────

    @Transactional
    fun assign(clientId: String, request: AssignClientRequest, actorUserId: String?): ClientAssignmentResponse {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val cid = UUID.fromString(clientId)

        val userId = try {
            UUID.fromString(request.userId)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid user id: ${request.userId}")
        }

        val user = loadUser(userId)
            ?: throw NoSuchElementException("User not found in this firm: ${request.userId}")

        if (!isEligible(user)) {
            throw IllegalArgumentException(
                "Role '${user.role}' is not eligible for client assignment " +
                "(requires STAFF, PARTNER or ACCOUNTANT)"
            )
        }

        // Dedicated file (self-heals legacy clients), then grant-or-409.
        val fileId = clientFileService.dedicatedFileIdFor(cid)

        val activeGrants = grantService.listGrantsForUser(userId.toString())
            .filter { it.clientFileId == fileId }
        if (activeGrants.isNotEmpty()) {
            throw com.nexora.core.exception.ConflictException(
                "User is already assigned to this client (grant ${activeGrants.first().id})"
            )
        }

        val savedGrant = try {
            grantService.grant(
                userId = userId.toString(),
                clientFileId = fileId.toString(),
                permission = "write",
                expiresAt = null,
                grantedBy = actorUserId
            )
        } catch (e: DataIntegrityViolationException) {
            // Race: a concurrent assign won between the check and the INSERT
            // (unique index on the dedicated file). Surface as 409.
            throw com.nexora.core.exception.ConflictException(
                "User is already assigned to this client"
            )
        }

        audit.record(
            action = AuditRecorder.Actions.CLIENT_ASSIGNED,
            resourceType = "client",
            details = mapOf(
                "client_id" to clientId,
                "user_id" to userId.toString(),
                "client_file_id" to fileId.toString(),
                "role" to user.role
            ),
            actorUserId = actorUserId,
            resourceId = clientId
        )

        return ClientAssignmentResponse(
            id = savedGrant.id.toString(),
            clientId = clientId,
            userId = userId.toString(),
            userName = user.name ?: userId.toString(),
            role = user.role,
            clientFileId = fileId.toString(),
            permission = "write",
            assignedAt = savedGrant.grantedAt
        )
    }

    // ── List assignments ────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun list(clientId: String): List<ClientAssignmentResponse> {
        val cid = UUID.fromString(clientId)
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val fileId = clientFileService.dedicatedFileIdFor(cid)

        val grantIds = jdbc.query(
            """
            SELECT id, user_id, granted_at FROM tenant_common.client_file_grants
            WHERE client_file_id = :cfid AND tenant_id = :tid AND firm_id = :fid
              AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > NOW())
            ORDER BY granted_at
            """.trimIndent(),
            mapOf("cfid" to fileId, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            Triple(
                rs.getObject("id", UUID::class.java),
                rs.getObject("user_id", UUID::class.java),
                rs.getTimestamp("granted_at")?.toInstant() ?: Instant.now()
            )
        }

        return grantIds.map { (grantId, userId, grantedAt) ->
            val user = loadUser(userId)
            ClientAssignmentResponse(
                id = grantId.toString(),
                clientId = cid.toString(),
                userId = userId.toString(),
                userName = user?.name ?: userId.toString(),
                role = user?.role ?: "UNKNOWN",
                clientFileId = fileId.toString(),
                permission = "write",
                assignedAt = grantedAt
            )
        }
    }

    // ── Unassign ────────────────────────────────────────────────────────────

    @Transactional
    fun unassign(clientId: String, userId: String, actorUserId: String?) {
        val cid = UUID.fromString(clientId)
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val uid = try {
            UUID.fromString(userId)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid user id: $userId")
        }

        // Verify the user belongs to this firm (a cross-firm user id must
        // 404, not 409 — no cross-tenant existence leak).
        if (loadUser(uid) == null) {
            throw NoSuchElementException("User not found in this firm: $userId")
        }

        val fileId = clientFileService.dedicatedFileIdFor(cid)

        val activeGrants = jdbc.query(
            """
            SELECT id, user_id FROM tenant_common.client_file_grants
            WHERE client_file_id = :cfid AND user_id = :uid
              AND tenant_id = :tid AND firm_id = :fid AND revoked_at IS NULL
            """.trimIndent(),
            mapOf("cfid" to fileId, "uid" to uid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            Pair(rs.getObject("id", UUID::class.java), rs.getObject("user_id", UUID::class.java))
        }

        if (activeGrants.isEmpty()) {
            throw NoSuchElementException("User is not assigned to this client")
        }

        // Revoke every active grant on this file for this user (an un-expired
        // direct grant is the assignment; expiry-cleanup happens naturally).
        activeGrants.forEach { (grantId, _) ->
            grantService.revoke(grantId.toString(), actorUserId)
        }

        audit.record(
            action = AuditRecorder.Actions.CLIENT_UNASSIGNED,
            resourceType = "client",
            details = mapOf(
                "client_id" to clientId,
                "user_id" to userId,
                "client_file_id" to fileId.toString(),
                "grant_ids" to activeGrants.map { it.first.toString() }
            ),
            actorUserId = actorUserId,
            resourceId = clientId
        )
    }

    // ── My clients ──────────────────────────────────────────────────────────

    /**
     * Requirement 7: "staff should only see clients assigned to them."
     * Returns the clients the caller has an ACTIVE file grant on — a direct
     * grant (Phase 6 assign) or a work-group membership grant (existing
     * §406 mechanism, kept intact). A client's archived status does not
     * revoke its file grants, so archived clients remain visible here while
     * the caller can still access their files.
     */
    @Transactional(readOnly = true)
    fun myClients(callerUserId: String): List<AssignedClientResponse> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val uid = UUID.fromString(callerUserId)

        val direct = jdbc.query(
            """
            SELECT DISTINCT cf.client_id, cf.id AS client_file_id
            FROM tenant_common.client_file_grants cfg
            JOIN tenant_common.client_files cf ON cf.id = cfg.client_file_id
            WHERE cfg.user_id = :uid AND cfg.tenant_id = :tid AND cfg.firm_id = :fid
              AND cfg.revoked_at IS NULL
              AND (cfg.expires_at IS NULL OR cfg.expires_at > NOW())
              AND cf.deleted_at IS NULL
            """.trimIndent(),
            mapOf("uid" to uid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            rs.getObject("client_id", UUID::class.java) to "direct"
        }

        val viaGroup = jdbc.query(
            """
            SELECT DISTINCT cf.client_id, cf.id AS client_file_id
            FROM tenant_common.work_group_members wgm
            JOIN tenant_common.client_files cf ON cf.id = wgm.client_file_id
            WHERE wgm.user_id = :uid AND wgm.tenant_id = :tid AND wgm.firm_id = :fid
              AND cf.deleted_at IS NULL
            """.trimIndent(),
            mapOf("uid" to uid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            rs.getObject("client_id", UUID::class.java) to "work_group"
        }

        val byClient = (direct + viaGroup).distinctBy { it.first }.associate { it.first to it.second }
        if (byClient.isEmpty()) return emptyList()

        val ids = byClient.keys
        return jdbc.query(
            """
            SELECT c.id, c.name, c.status
            FROM tenant_common.clients c
            WHERE c.id = ANY(:ids) AND c.tenant_id = :tid AND c.firm_id = :fid
              AND c.deleted_at IS NULL
            ORDER BY c.name
            """.trimIndent(),
            mapOf("ids" to ids.toTypedArray(), "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            val clientUuid = rs.getObject("id", UUID::class.java)
            AssignedClientResponse(
                clientId = clientUuid.toString(),
                name = rs.getString("name"),
                status = rs.getString("status"),
                permission = byClient[clientUuid] ?: "direct"
            )
        }
    }
}
