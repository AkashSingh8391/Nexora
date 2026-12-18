package com.haawks.core.service

import com.haawks.core.domain.ClientFileGrant
import com.haawks.core.domain.WorkGroupMember
import com.haawks.core.repository.ClientFileGrantRepository
import com.haawks.core.repository.WorkGroupMemberRepository
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.*

@Service
open class ClientFileGrantService(
    private val grantRepo: ClientFileGrantRepository,
    private val memberRepo: WorkGroupMemberRepository,
    private val audit: AuditRecorder,
    private val jdbc: NamedParameterJdbcTemplate
) {

    /**
     * §407: "A deactivated account cannot access archived history."
     *
     * Status is checked on every access decision (not minted into the JWT),
     * so `POST /team/members/{id}/deactivate` cuts a member's file + grant
     * access off immediately — even for a session signed in before the
     * deactivation. Reinstatement restores it automatically (grants were
     * never deleted, only gated).
     */
    open fun isStatusActive(userId: String): Boolean {
        val status = jdbc.query(
            "SELECT status FROM tenant_common.users WHERE id = :id AND deleted_at IS NULL",
            mapOf("id" to UUID.fromString(userId))
        ) { rs, _ -> rs.getString("status") }.firstOrNull()
        return status == "ACTIVE"
    }

    // ── Direct grants ──────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun listGrantsForUser(userId: String): List<ClientFileGrant> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        return grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(
            UUID.fromString(userId), tenantId, firmId
        )
    }

    @Transactional
    fun grant(userId: String, clientFileId: String, permission: String, expiresAt: String?, grantedBy: String?): ClientFileGrant {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val existing = grantRepo.findByUserIdAndClientFileIdAndRevokedAtIsNull(
            UUID.fromString(userId), UUID.fromString(clientFileId)
        )
        if (existing != null) {
            throw IllegalArgumentException("Grant already exists for this user/file")
        }

        val grant = ClientFileGrant(
            tenantId = tenantId,
            firmId = firmId,
            userId = UUID.fromString(userId),
            clientFileId = UUID.fromString(clientFileId),
            permission = permission,
            grantedBy = grantedBy?.let { UUID.fromString(it) },
            expiresAt = expiresAt?.let { Instant.parse(it) }
        )
        val saved = grantRepo.save(grant)

        audit.record(
            action = AuditRecorder.Actions.CLIENT_FILE_GRANTED,
            resourceType = "client_file_grant",
            details = mapOf(
                "user_id" to userId,
                "client_file_id" to clientFileId,
                "permission" to permission,
                "expires_at" to (expiresAt ?: "")
            ),
            actorUserId = grantedBy,
            resourceId = saved.id.toString()
        )
        return saved
    }

    @Transactional
    fun revoke(grantId: String, revokedBy: String?) {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        val grant = grantRepo.findById(UUID.fromString(grantId))
            .orElseThrow { NoSuchElementException("Grant not found") }

        if (grant.tenantId != tenantId || grant.firmId != firmId) {
            throw IllegalArgumentException("Grant does not belong to this firm")
        }

        grant.revokedAt = Instant.now()
        grantRepo.save(grant)

        audit.record(
            action = AuditRecorder.Actions.CLIENT_FILE_GRANT_REVOKED,
            resourceType = "client_file_grant",
            details = mapOf(
                "grant_id" to grantId,
                "user_id" to grant.userId.toString(),
                "client_file_id" to grant.clientFileId.toString()
            ),
            actorUserId = revokedBy,
            resourceId = grantId
        )
    }

    /**
     * Idempotent setter for a user's direct client-file grant — the "independent
     * Read / Write toggles" of the Firm Admin staff-access screen, expressed as
     * one effective permission level per (user, client file):
     *
     *  - `"read"`  ⇒ the user may view / download / search the file's documents.
     *  - `"write"` ⇒ read plus upload / update / rename / move (a write grant
     *    satisfies the read requirement in [hasAccess]).
     *  - `"none"`  ⇒ revoke every live direct grant on the file (work-group
     *    grants are a separate source and are untouched, by design).
     *
     * One live grant row is the source of truth for the direct level: a level
     * change (none/read ⇒ write or ⇒ read) updates that row in place and
     * revokes any leftover rows of the old level; `none` revokes every live
     * row (revoked_at stamped — the trail keeps the before-image). Each
     * transition is audit-sealed as `client_file.grant_updated` with
     * before/after, so grants, updates AND revocations are all in the trail.
     * A no-op call (already at the requested level) returns the existing row
     * (`none` with nothing live returns null) and seals no audit event.
     * Work-group grants are a separate access source and are untouched.
     */
    @Transactional
    fun updateDirectPermission(userId: String, clientFileId: String, desired: String, updatedBy: String?): ClientFileGrant? {
        require(desired in PERM_READ || desired in PERM_WRITE || desired in PERM_NONE) {
            "Invalid permission: $desired (expected read, write or none)"
        }
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val uid = UUID.fromString(userId)
        val cfid = UUID.fromString(clientFileId)

        // §407 live status gate, same as every other grant mutation: a
        // deactivated account's grant set is frozen until reinstated.
        if (!isStatusActive(userId)) {
            throw IllegalArgumentException("Cannot update grants for a deactivated user")
        }

        val live = grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(
            uid, cfid, tenantId, firmId
        )
        val before = previousPermission(live)
        if (before == desired) return live.firstOrNull() // already at this level: no-op

        if (desired == PERM_NONE) {
            // Revocation: every live row is stamped revoked_at; the audit trail
            // keeps the before-image (previous_permission) for the sealed event.
            live.forEach { it.revokedAt = Instant.now() }
            grantRepo.saveAll(live)
            audit.record(
                action = AuditRecorder.Actions.CLIENT_FILE_GRANT_UPDATED,
                resourceType = "client_file_grant",
                details = mapOf(
                    "user_id" to userId,
                    "client_file_id" to clientFileId,
                    "previous_permission" to before,
                    "permission" to PERM_NONE,
                    "revoked_grant_ids" to live.map { it.id.toString() }
                ),
                actorUserId = updatedBy,
                resourceId = live.first().id.toString()
            )
            return null
        }

        if (live.isNotEmpty()) {
            // Grant or level change on an existing direct grant: one live row
            // is the source of truth for the direct level (write ⇒ read
            // downgrades it in place; no orphaned higher-level rows remain).
            // The row's expiry is preserved — the toggles manage the level,
            // not the TTL (that stays the legacy POST endpoint's concern).
            val existing = live.first()
            existing.permission = desired
            // Defensive: if more than one live row ever exists for this
            // (user, file) — the legacy POST endpoint forbids it, but two
            // write paths racing could theoretically leave one — revoke the
            // leftovers so the updated row alone stays the source of truth.
            val leftovers = live.drop(1)
            leftovers.forEach { it.revokedAt = Instant.now() }
            val saved = grantRepo.save(existing)
            if (leftovers.isNotEmpty()) grantRepo.saveAll(leftovers)
            audit.record(
                action = AuditRecorder.Actions.CLIENT_FILE_GRANT_UPDATED,
                resourceType = "client_file_grant",
                details = mapOf(
                    "user_id" to userId,
                    "client_file_id" to clientFileId,
                    "previous_permission" to before,
                    "permission" to desired,
                    "grant_id" to saved.id.toString()
                ),
                actorUserId = updatedBy,
                resourceId = saved.id.toString()
            )
            return saved
        }

        val grant = ClientFileGrant(
            tenantId = tenantId,
            firmId = firmId,
            userId = uid,
            clientFileId = cfid,
            permission = desired,
            grantedBy = updatedBy?.let { UUID.fromString(it) }
        )
        val saved = grantRepo.save(grant)
        audit.record(
            action = AuditRecorder.Actions.CLIENT_FILE_GRANT_UPDATED,
            resourceType = "client_file_grant",
            details = mapOf(
                "user_id" to userId,
                "client_file_id" to clientFileId,
                "previous_permission" to before,
                "permission" to desired,
                "grant_id" to saved.id.toString()
            ),
            actorUserId = updatedBy,
            resourceId = saved.id.toString()
        )
        return saved
    }

    companion object {
        private const val PERM_READ = "read"
        private const val PERM_WRITE = "write"
        private const val PERM_NONE = "none"

        /** Effective direct level of a live grant set: write > read > none. */
        private fun previousPermission(live: List<ClientFileGrant>): String =
            when {
                live.any { it.permission == PERM_WRITE } -> PERM_WRITE
                live.any { it.permission == PERM_READ } -> PERM_READ
                else -> PERM_NONE
            }
    }

    // ── Access check (direct grant + work group membership grant) ──────────────

    /**
     * Returns true if the user has access to the client file via ANY of:
     *   1. A direct grant in client_file_grants
     *   2. A work_group_members entry with a matching client_file_id
     *
     * This implements the architecture's two-tier access model (§406 acceptance case):
     * "Remove the direct grant: only Working papers [via group] remains visible."
     */
    @Transactional(readOnly = true)
    fun hasAccess(userId: String, clientFileId: String, requiredPermission: String): Boolean {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val uid = UUID.fromString(userId)
        val cfid = UUID.fromString(clientFileId)
        val now = Instant.now()

        // 0. §407 live status gate: a deactivated (SUSPENDED) account holds
        //    no access even though its grants still exist. Checked per-call
        //    (not in the JWT) so deactivation cuts a live session off
        //    immediately, and reinstation restores it.
        if (!isStatusActive(userId)) {
            return false
        }

        // 1. Direct grant
        val directGrants = grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(uid, tenantId, firmId)
        val hasDirect = directGrants.any { g ->
            val expiresAt = g.expiresAt
            g.clientFileId == cfid &&
            (expiresAt == null || expiresAt.isAfter(now)) &&
            (g.permission == requiredPermission || g.permission == "write")
        }
        if (hasDirect) return true

        // 2. Work group membership grant (§406: group grant controls access)
        val workGroupMembers = memberRepo.findByUserIdAndTenantIdAndFirmId(uid, tenantId, firmId)
        val hasGroupGrant = workGroupMembers.any { m ->
            m.clientFileId == cfid &&
            (m.permission == requiredPermission || m.permission == "write")
        }
        if (hasGroupGrant) return true

        return false
    }

    /**
     * Returns all effective file grants for a user (direct + via work groups).
     * Used by the frontend to show "what can this user see" in the Firm Admin view.
     */
    @Transactional(readOnly = true)
    fun listEffectiveGrants(userId: String): List<Map<String, String>> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val uid = UUID.fromString(userId)
        val result = mutableListOf<Map<String, String>>()

        // Direct grants
        val direct = grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(uid, tenantId, firmId)
        for (g in direct) {
            result.add(mapOf(
                "type" to "direct",
                "clientFileId" to g.clientFileId.toString(),
                "permission" to g.permission,
                "grantedAt" to g.grantedAt.toString(),
                "source" to "Direct grant"
            ))
        }

        // Work group membership grants
        val memberships = memberRepo.findByUserIdAndTenantIdAndFirmId(uid, tenantId, firmId)
        for (m in memberships) {
            if (m.clientFileId != null) {
                result.add(mapOf(
                    "type" to "work_group",
                    "clientFileId" to m.clientFileId.toString(),
                    "permission" to m.permission,
                    "grantedAt" to m.joinedAt.toString(),
                    "source" to "Work group membership (group ${m.workGroupId})"
                ))
            }
        }

        return result
    }
}
