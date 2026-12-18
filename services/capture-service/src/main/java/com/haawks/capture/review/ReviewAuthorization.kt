package com.haawks.capture.review

import com.haawks.capture.store.UuidBinds
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import com.fasterxml.jackson.databind.ObjectMapper

/**
 * Reviewer permission validation for the Review Queue (§7 "Only authorized
 * staff may access review records. Validate reviewer permissions before
 * approving or correcting documents.").
 *
 * A reviewer is authorized to act on a queue item when:
 *  1. They are a LIVE user of the SAME tenant + firm as the item
 *     (`users.status = 'ACTIVE'`, `deleted_at IS NULL`, tenant/firm-scoped).
 *  2. Their role carries a review capability. The capability vocabulary
 *     reuses the enforced client-file permissions (V23/V30 +
 *     [TeamService.standardRoleCatalog]):
 *     - **read-only access** (list / view details) needs any
 *       `client_file:read` OR `client_file:preview` OR `client_file:download`
 *       capability — the staff roles already carry these, and FIRM_ADMIN's
 *       `*` covers everything.
 *     - **decide / correct** (approve, reject, correct classification,
 *       assign a client) needs `client_file:write` OR `clients:write` — the
 *       same capability core-app's document-ops endpoints gate on. FIRM_ADMIN
 *       (`*`) passes; STAFF/PARTNER/ACCOUNTANT (client_file:write) and
 *       PARTNER/ACCOUNTANT (clients:write) pass; CLIENT/READ_ONLY roles
 *       fail → their reviewer access is denied, fail-closed.
 *
 * All reads are tenant- AND firm-scoped (RLS second layer on Postgres), so
 * a user in another tenant/firm is invisible → not authorized.
 */
class ReviewAuthorization(
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    private val READ_CAPS = setOf("client_file:read", "client_file:preview", "client_file:download")
    private val WRITE_CAPS = setOf("client_file:write", "clients:write")

    private data class RoleCaps(val name: String, val perms: Set<String>)

    /**
     * All capabilities a user holds across their roles, within the acting
     * tenant + [firmId] (tenant-scoped by the acting [TenantContext]; on
     * PostgreSQL RLS on `users`/`roles` is the second layer — a user from
     * another tenant is invisible, fail-closed).
     */
    fun userPermissions(userId: String, firmId: String): Set<String> {
        // Explicit fail-closed: no acting tenant → no permission read.
        val tenant = requireNotNull(com.haawks.shared.tenant.TenantContext.tenantId()) {
            "ReviewAuthorization: no acting tenant bound — refusing to read a tenant-scoped table"
        }
        // Two role sources, unioned:
        //   1. users.role_id → roles — the source of truth the REST of the
        //      platform writes and reads (TeamService.changeMemberRole updates
        //      users.role_id; identity-service mints the JWT `perms` claim from
        //      it; core-app's RBAC + client assignment all join roles on
        //      u.role_id). Production code NEVER writes user_roles, so the
        //      join-only read below used to return an empty set for every
        //      real user → the whole review queue 403'd.
        //   2. user_roles → roles — the V3 multi-role mapping, still honoured
        //      (tests seed it; a future multi-role design writes it).
        // tenant_id is scoped EXPLICITLY (not just via RLS on Postgres): the
        // H2 test mirror has no RLS, so a user row in another tenant must be
        // invisible here too — the same WHERE-clause second layer as every
        // other store in this module (§7 tenant isolation).
        // The legacy leg joins `r.firm_id = u.firm_id` exactly like core-app
        // does: a stale/foreign-firm role_id must not leak its permissions
        // into this firm's gate (fail-closed).
        val perms = jdbc.query(
            "SELECT DISTINCT r.permissions FROM tenant_common.users u " +
                "LEFT JOIN tenant_common.roles r ON r.id = u.role_id AND r.firm_id = u.firm_id " +
                "WHERE u.id = :userId AND u.tenant_id = :tenantId AND u.firm_id = :firmId " +
                "AND u.deleted_at IS NULL AND u.status = 'ACTIVE' " +
                "UNION " +
                "SELECT r.permissions FROM tenant_common.users u " +
                "JOIN tenant_common.user_roles ur ON ur.user_id = u.id " +
                "JOIN tenant_common.roles r ON r.id = ur.role_id " +
                "WHERE u.id = :userId AND u.tenant_id = :tenantId AND u.firm_id = :firmId " +
                "AND u.deleted_at IS NULL AND u.status = 'ACTIVE'",
            MapSqlParameterSource()
                .addValue("userId", UuidBinds.bind(userId))
                .addValue("tenantId", UuidBinds.bind(tenant))
                .addValue("firmId", UuidBinds.bind(firmId)),
            { rs, _ -> rs.getString("permissions") }
        )
        // The "*" wildcard is kept as a literal capability — canRead/canDecide
        // treat it as covering every capability (V23 role catalog).
        return perms.flatMap { parsePerms(it) }.toSet()
    }

    private fun parsePerms(raw: String?): Set<String> {
        val node = runCatching { objectMapper.readTree(raw) }.getOrNull() ?: return emptySet()
        if (node?.isArray != true) return emptySet()
        return node.map { it.asText() }.toSet()
    }

    fun canRead(userId: String, firmId: String): Boolean =
        userPermissions(userId, firmId).any { it == "*" || it in READ_CAPS }

    fun canDecide(userId: String, firmId: String): Boolean =
        userPermissions(userId, firmId).any { it == "*" || it in WRITE_CAPS }

    /**
     * True when this ACTIVE user's role carries the `*` wildcard — the
     * object-tier bypass (FIRM_ADMIN, §405/§406 two-tier model): such a
     * caller is NOT gated by per-client-file grants. Used by the filing
     * stage's grant check (§9 "never trust the tier below the role").
     */
    fun bypassesObjectGrants(userId: String, firmId: String): Boolean =
        userPermissions(userId, firmId).contains("*")

    /** Null is the admin bypass. An empty result grants nothing. */
    fun permittedFiles(user: String, firm: String, document: String? = null, write: Boolean = false): Map<String, String>? {
        if (bypassesObjectGrants(user, firm)) return null
        val tenant = requireNotNull(com.haawks.shared.tenant.TenantContext.tenantId())
        val params = MapSqlParameterSource()
        val grant = com.haawks.capture.search.objectTierClause("cf.id", user, tenant, firm, params, write)
        val match = if (document == null) "" else {
            params.addValue("doc", UuidBinds.bind(document))
            " AND EXISTS (SELECT 1 FROM tenant_common.files f WHERE f.id=:doc AND f.tenant_id=:tid " +
                "AND f.firm_id=:fid AND f.deleted_at IS NULL AND f.client_file_id=cf.id)"
        }
        return jdbc.query("SELECT cf.id, cf.client_id FROM tenant_common.client_files cf " +
            "WHERE cf.tenant_id=:tid AND cf.firm_id=:fid AND cf.deleted_at IS NULL AND $grant$match",
            params, { rs, _ -> rs.getString(1) to rs.getString(2) }).toMap()
    }
}
