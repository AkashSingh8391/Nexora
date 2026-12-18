package com.haawks.core.service

import com.haawks.core.dto.ClientActivitiesRequest
import com.haawks.core.dto.ClientActivitiesResponse
import com.haawks.core.dto.ClientActivityItem
import com.haawks.core.dto.PaginationMeta
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Phase 7: client activity history.
 *
 * READ-ONLY view over the existing tamper-evident [AuditRecorder] chain —
 * no separate logging system. Each item carries `chainSeq` + `eventHash`
 * so a consumer can re-verify integrity against the firm's full chain
 * (`GET /api/v1/audit/verify` recomputes it).
 *
 * Access model (req: "prevent unauthorized audit access"): the endpoint is
 * gated by `clients:read` (RBACInterceptor) AND [ClientService.canAccess]
 * (object-level: firm-admin sees every client; staff/partners only clients
 * they are assigned to). A client the caller cannot access 404s — the same
 * shape [ClientService.getById] uses, so no cross-client existence leaks.
 *
 * Privacy: only business-relevant fields are projected (action, actor,
 * timestamp, chain fields, recorded `details`). `ip_address` /
 * `user_agent` and security-domain events are never exposed here, and
 * nothing a client flow records ever contains passwords or tokens.
 */
@Service
class ClientActivityService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val clientService: ClientService
) {

    /** The 7 tracked client-lifecycle actions → spec display names. */
    private val trackedActions = mapOf(
        "client.created" to "CLIENT_CREATED",
        "client.updated" to "CLIENT_UPDATED",
        "client.status_changed" to "CLIENT_STATUS_CHANGED",
        "client.archived" to "CLIENT_ARCHIVED",
        "client.restored" to "CLIENT_RESTORED",
        "client.assigned" to "STAFF_ASSIGNED",
        "client.unassigned" to "STAFF_REMOVED"
    )

    @Transactional(readOnly = true)
    fun activities(clientId: String, request: ClientActivitiesRequest): ClientActivitiesResponse {
        // ISSUE 4: re-validate at the service boundary. The DTO's init-block
        // `require(...)` only runs when Spring constructs the object via the
        // full constructor; for property-bound query params Spring may
        // instantiate with defaults and set fields after, so the guard must
        // live here to guarantee a 400 (not a 500 / mis-mapped 404) on any
        // invalid page/size/order/action.
        validateActivitiesRequest(request)
        val tenantId = UUID.fromString(
            TenantContext.tenantId() ?: throw IllegalStateException("Missing tenant context")
        )
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val cid = try {
            UUID.fromString(clientId)
        } catch (e: Exception) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Client not found"
            )
        }

        // Object-level gate: the caller must be able to see this client at
        // all (admins via "*", staff/partners via assignment grants).
        if (!clientService.canAccess(cid)) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found or access denied"
            )
        }

        // Named params can't carry dots, so each action literal is bound
        // under a dot-free key (client.created → :client_created).
        val params = mutableMapOf<String, Any>(
            "tid" to tenantId, "fid" to firmId, "cid" to cid
        )
        val inClause = "(${trackedActions.keys.joinToString(", ") { ":" + it.replace(".", "_") }})"
        trackedActions.keys.forEach { a -> params[a.replace(".", "_")] = a }
        val whereSql = """
            ae.tenant_id = :tid AND ae.firm_id = :fid
              AND ae.resource_type = 'client' AND ae.resource_id = :cid
              AND ae.action IN $inClause
        """.trimIndent()

        // ISSUE 4: order is allowlisted (ASC/DESC); anything else → 400,
        // never a raw sort term in the SQL.
        val order = if (request.order.equals("ASC", ignoreCase = true)) "ASC" else "DESC"

        // Optional single-action filter. An action outside the tracked
        // catalog is a client error (400), not a NoSuchElementException →
        // mis-mapped 404 or 500.
        val actionFilterSql = if (request.action != null) " AND ae.action = :filterAction" else ""
        if (request.action != null) {
            val rawAction = trackedActions.entries.firstOrNull { it.value == request.action }?.key
                ?: throw IllegalArgumentException(
                    "action must be one of: ${trackedActions.values.joinToString(", ")}"
                )
            params["filterAction"] = rawAction
        }
        val whereFull = "$whereSql$actionFilterSql"

        val totalCount = jdbc.query(
            """
            SELECT COUNT(*) FROM tenant_common.audit_events ae
            WHERE $whereFull
            """.trimIndent(),
            params
        ) { rs, _ -> rs.getLong(1) }.firstOrNull() ?: 0L

        val offset = request.page * request.size
        val rows = jdbc.query(
            """
            SELECT ae.id, ae.action, ae.actor_user_id,
                   u.first_name, u.last_name, u.email,
                   ae.occurred_at, ae.chain_seq, ae.event_hash, ae.details
            FROM tenant_common.audit_events ae
            LEFT JOIN tenant_common.users u ON u.id = ae.actor_user_id AND u.deleted_at IS NULL
            WHERE $whereFull
            ORDER BY ae.occurred_at $order, ae.chain_seq $order
            LIMIT :limit OFFSET :offset
            """.trimIndent(),
            params + mapOf("limit" to request.size, "offset" to offset)
        ) { rs, _ ->
            val action = rs.getString("action")
            val first = rs.getString("first_name")
            val last = rs.getString("last_name")
            ClientActivityItem(
                id = rs.getString("id"),
                action = action,
                actionName = trackedActions[action] ?: action,
                actorUserId = rs.getObject("actor_user_id", UUID::class.java)?.toString(),
                // ISSUE 5: safe display fallback — never null, never a 500.
                // 1) full name, 2) email (the only stable identifier the
                // users table carries besides the name; there is no
                // username column), 3) the literal "Unknown User" when the
                // actor row is missing/orphaned (LEFT JOIN all-NULL).
                actorName = clientActivityActorDisplayName(first, last, rs.getString("email")),
                occurredAt = rs.getTimestamp("occurred_at").toInstant().toString(),
                chainSeq = rs.getLong("chain_seq").takeIf { !rs.wasNull() },
                eventHash = rs.getString("event_hash"),
                details = parseDetails(rs.getString("details"))
            )
        }

        val totalPages = ((totalCount + request.size - 1) / request.size).toInt()
        return ClientActivitiesResponse(
            clientId = cid.toString(),
            activities = rows,
            pagination = PaginationMeta(
                page = request.page,
                size = request.size,
                totalElements = totalCount,
                totalPages = totalPages,
                hasNext = request.page < totalPages - 1,
                hasPrevious = request.page > 0
            )
        )
    }

    private fun parseDetails(json: String?): Map<String, Any?> =
        if (json.isNullOrBlank()) emptyMap()
        else try {
            val om = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            om.readValue(
                json,
                om.typeFactory.constructMapType(Map::class.java, String::class.java, Any::class.java)
            )
        } catch (e: Exception) {
            emptyMap()
        }

    /**
     * ISSUE 4: service-boundary validation, returning 400 (via
     * [IllegalArgumentException]) for out-of-range values. Placed here — not
     * only in the DTO's init block — because Spring's binding of an
     * immutable query-param object does not reliably invoke the init-block
     * `require(...)` on the *bound* values; this guard guarantees a 400
     * (never a 500, never a mis-mapped 404) for order=DIAGONAL, size=200,
     * page=-1, action=BOGUS, etc.
     */
    private fun validateActivitiesRequest(request: ClientActivitiesRequest) {
        require(request.page >= 0) { "page must be >= 0" }
        require(request.size in 1..100) { "size must be between 1 and 100" }
        val order = request.order.uppercase()
        require(order == "ASC" || order == "DESC") { "order must be ASC or DESC" }
        if (request.action != null) {
            require(request.action in trackedActions.values) {
                "action must be one of: ${trackedActions.values.joinToString(", ")}"
            }
        }
    }
}

/**
 * ISSUE 5 (top-level so it is unit-testable — the JDBC row mapper that
 * calls it is mocked in the service tests): the safe actor display-name
 * fallback. Never returns null, so the activity API cannot 500 when the
 * actor profile is incomplete or orphaned (LEFT JOIN all-NULL):
 *
 *   1. "First Last" — both, or whichever of the two exists (trimmed)
 *   2. the actor's email — the only stable identifier besides the name
 *      (the users table has no username column)
 *   3. "Unknown User"
 */
fun clientActivityActorDisplayName(first: String?, last: String?, email: String?): String {
    val name = listOfNotNull(first, last).joinToString(" ").trim()
    if (name.isNotBlank()) return name
    if (!email.isNullOrBlank()) return email
    return "Unknown User"
}
