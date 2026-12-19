package com.nexora.core.service

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * Platform-operations reads for the SYSTEM_ADMIN console (PRD: verification,
 * firm metadata, legal hold, feature flags — NO firm file/email/chat content).
 *
 * Cross-tenant by design: every query reads the V12 `platform_ops_*`
 * SECURITY DEFINER views, which are the ONLY sanctioned cross-tenant read
 * path for the runtime role (nexora_app keeps zero base-table rights on the
 * underlying tenant tables it cannot see through its own tenant GUC). All
 * views are metadata-only — names, counts, statuses, timestamps — so the
 * privacy boundary is enforced at the data-model level.
 */
@Service
class PlatformService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val audit: AuditRecorder,
) {

    /**
     * The requesting platform user (set by AuthInterceptor from the verified
     * JWT / X-User-ID). Used to seal the audit event; may be blank in tests.
     */
    private fun actingUser(): String? {
        val attrs =
            org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                as? org.springframework.web.context.request.ServletRequestAttributes
                ?: return null
        val attr = attrs.request.getAttribute("X-User-ID") as? String
        return attr?.takeIf { it.isNotBlank() }
    }

    /**
     * "Approve" action: flip the firm's professional verification
     * PENDING → APPROVED and activate its PENDING members in one
     * SECURITY DEFINER call (V17 `platform_ops_approve_firm_verification`
     * — strictly a superset of the legacy V14 `platform_ops_approve_users`,
     * which flipped member status only and left `verification_status`
     * untouched, so the connector's approval gate stayed closed). Cross-
     * tenant write through the V16/V17 function, sealed into the platform
     * tenant's audit chain. Returns the number of rows activated (0 =
     * nothing to do, e.g. already APPROVED).
     */
    fun approveFirm(firmId: String): Int = execute(
        firmId,
        "SELECT tenant_common.platform_ops_approve_firm_verification(:id)",
        AuditRecorder.Actions.PLATFORM_FIRM_APPROVED
    )

    private fun execute(firmId: String, sql: String, action: String): Int {
        val id = try {
            java.util.UUID.fromString(firmId)
        } catch (e: IllegalArgumentException) {
            return 0
        }
        val affected = jdbc.queryForList(sql, mutableMapOf("id" to id)).firstOrNull()
            ?.values?.firstOrNull()?.let { (it as? Number)?.toInt() } ?: 0
        audit.record(
            action = action,
            resourceType = "user",
            details = mapOf("firmId" to firmId, "affected" to affected),
            actorUserId = actingUser(),
            actorType = "USER",
            resourceId = id.toString()
        )
        return affected
    }

    /** Overview stats: counts across all firms/users/subscriptions. */
    fun overview(): Map<String, Any?> = mapOf(
        "firms" to scalar("SELECT count(*) FROM tenant_common.platform_ops_firms"),
        "members" to scalar("SELECT count(*) FROM tenant_common.platform_ops_members"),
        "pending" to scalar(
            "SELECT count(DISTINCT firm_id) FROM tenant_common.platform_ops_firms WHERE verification_status = 'PENDING'"
        ),
        "activeHolds" to activeHolds(),
        "latestAudit" to latestAudit(),
    )

    /** Verification is firm-level even when all members are already active. */
    fun queue(): List<Map<String, Any?>> = rows(
        """
        SELECT DISTINCT firm_id, tenant_id, firm_name, firm_email, firm_created_at, verification_status
        FROM tenant_common.platform_ops_firms
        WHERE verification_status = 'PENDING'
        ORDER BY firm_created_at DESC, firm_name, firm_id
        """.trimIndent()
    )

    /** Firm directory: one row per firm with usage metadata. */
    fun firms(limit: Int = 200): List<Map<String, Any?>> = rows(
        """
        SELECT firm_id, tenant_id, firm_name, company_number, city, postcode, country,
               firm_email, firm_created_at, verification_status, member_count, pending_count,
               plan_tier, subscription_status, current_period_end, cancel_at_period_end
        FROM tenant_common.platform_ops_firms
        ORDER BY firm_created_at DESC, firm_name
        LIMIT :limit
        """.trimIndent(),
        mutableMapOf("limit" to limit)
    )

    /** Cross-tenant governance history (audit action/resource, no payloads). */
    fun audit(limit: Int = 50): List<Map<String, Any?>> = rows(
        """
        SELECT id, tenant_id, firm_id, action, resource_type, occurred_at,
               firm_name, tenant_name
        FROM tenant_common.platform_ops_audit
        ORDER BY occurred_at DESC
        LIMIT :limit
        """.trimIndent(),
        mutableMapOf("limit" to limit)
    )

    /**
     * Legal holds: there is no holds table in the schema yet (doc §19.3,
     * Admin Service Sprint 10). Until one lands, "active holds" is derived
     * from subscription state (cancel_at_period_end on an ACTIVE sub) so the
     * console always has a real, inspectable signal — never fake counts.
     */
    fun activeHolds(): Int = scalar(
        """
        SELECT count(*) FROM tenant_common.platform_ops_firms
        WHERE subscription_status = 'ACTIVE' AND cancel_at_period_end
        """.trimIndent()
    ).toInt()

    private fun latestAudit(): Map<String, Any?>? {
        val r = rows(
            """
            SELECT action, resource_type, occurred_at, firm_name, tenant_name
            FROM tenant_common.platform_ops_audit
            ORDER BY occurred_at DESC LIMIT 1
            """.trimIndent()
        ).firstOrNull() ?: return null
        // 'to' binds tighter than '?:', so the elvis must be parenthesised
        // or the pair is built from a String before the fallback applies.
        return mapOf(
            "action" to r["action"]?.toString(),
            "resourceType" to r["resource_type"]?.toString(),
            "occurredAt" to r["occurred_at"]?.toString(),
            "firm" to (r["firm_name"]?.toString() ?: r["tenant_name"]?.toString()),
        )
    }

    // Spring 7's queryForList needs a param source; a no-param query passes
    // an empty MutableMap (the Java overload is MutableMap-keyed, so the
    // immutable emptyMap()/mapOf() builders don't match).
    private fun scalar(sql: String): Long =
        rows(sql).firstOrNull()?.values?.firstOrNull()?.let { (it as? Number)?.toLong() } ?: 0L

    private fun rows(
        sql: String,
        params: MutableMap<String, Any?> = mutableMapOf(),
    ): List<Map<String, Any?>> = jdbc.queryForList(sql, params)

}
