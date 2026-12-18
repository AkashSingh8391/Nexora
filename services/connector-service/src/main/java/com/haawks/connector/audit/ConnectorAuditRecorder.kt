package com.haawks.connector.audit

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.connector.store.UuidBinds
import com.haawks.shared.audit.AuditHashing
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Seals connector-registry actions into the SAME shared tamper-evident
 * audit chain as core-app / identity-service / capture-service
 * (`tenant_common.audit_events`, hash-linked via [AuditHashing]). One
 * tenant has a single ordered, hash-linked trail across all services
 * (§7: "The system shall record sync and capture outcomes in the audit
 * trail" — connect / disconnect / status-probe outcomes are recorded here).
 *
 * Same pattern as capture-service's [com.haawks.capture.review.ReviewAuditRecorder]:
 * the per-tenant chain head is read under an in-JVM lock and committed in
 * one INSERT carrying the computed previous_hash + event_hash; the DB
 * unique index on (tenant_id, chain_seq) is the cross-JVM backstop.
 *
 * A registry action is firm-scoped (the connection row is firm-level), so
 * the acting [TenantContext] carries BOTH the tenant and the firm, and the
 * event is sealed with `actor_type = 'USER'` when a verified staff id is
 * present and `'SYSTEM'` for the background drain / probe loop (which has
 * no staff actor — only the firm it acts under).
 *
 * An audit write failure NEVER fails the connection operation (the registry
 * row is the decision of record; the chain is the history) — logged, not
 * thrown.
 */
class ConnectorAuditRecorder(
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    object Actions {
        const val CONNECTED = "connector.connected"
        const val DISCONNECTED = "connector.disconnected"
        const val STATUS_PROBED = "connector.status_probed"
        const val BULK_CREATED = "bulk_import.created"
        const val BULK_COMPLETED = "bulk_import.completed"
        const val BULK_FAILED = "bulk_import.failed"
    }

    private val log = LoggerFactory.getLogger(ConnectorAuditRecorder::class.java)
    private val tenantLocks = ConcurrentHashMap<String, Any>()

    private fun headFor(tenantId: String): Pair<String, Long> =
        synchronized(tenantLocks.computeIfAbsent(tenantId) { Any() }) {
            val row = jdbc.query(
                "SELECT chain_seq, event_hash FROM tenant_common.audit_events " +
                    "WHERE tenant_id = :tenantId AND chain_seq IS NOT NULL " +
                    "ORDER BY chain_seq DESC LIMIT 1",
                MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenantId))
            ) { rs, _ ->
                Pair(rs.getLong("chain_seq"), rs.getString("event_hash"))
            }.firstOrNull()
            Pair(row?.second ?: AuditHashing.GENESIS, (row?.first ?: 0L) + 1L)
        }

    /**
     * Seal one chained event for the acting tenant/firm. [actorUserId] null
     * → `actor_type = 'SYSTEM'` (the background loop); otherwise `'USER'`.
     * The details map is serialised EXACTLY as hashed (the shared
     * pre-image round-trips only when the stored bytes equal the input).
     */
    fun record(
        action: String,
        resourceType: String,
        details: Map<String, Any?>,
        actorUserId: String?,
        resourceId: String? = null
    ) {
        val tenantId = TenantContext.tenantId() ?: run {
            log.debug("connector audit skipped: no tenant context for $action")
            return
        }
        val firmId = TenantContext.firmId()
        val actorType = if (actorUserId == null) "SYSTEM" else "USER"

        val (prevHash, seq) = headFor(tenantId)
        val detailsJson = objectMapper.writeValueAsString(details)
        val occurredAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)

        val eventHash = AuditHashing.eventHash(
            previousHash = prevHash,
            chainSeq = seq,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            actorUserId = actorUserId,
            actorType = actorType,
            details = detailsJson,
            occurredEpochSec = occurredAt.epochSecond
        )

        try {
            jdbc.update(
                "INSERT INTO tenant_common.audit_events " +
                    "(id, tenant_id, firm_id, actor_user_id, actor_type, action, resource_type, " +
                    " resource_id, details, occurred_at, chain_seq, previous_hash, event_hash) " +
                    "VALUES (:id, :tenantId, :firmId, :actor, :actorType, :action, :resourceType, " +
                    " :resourceId, :details, :occurredAt, :seq, :prevHash, :eventHash)",
                MapSqlParameterSource()
                    .addValue("id", UUID.randomUUID())
                    .addValue("tenantId", UuidBinds.bind(tenantId))
                    .addValue("firmId", UuidBinds.bind(firmId))
                    .addValue("actor", UuidBinds.bind(actorUserId))
                    .addValue("actorType", actorType)
                    .addValue("action", action)
                    .addValue("resourceType", resourceType)
                    .addValue("resourceId", UuidBinds.bind(resourceId))
                    .addValue("details", detailsJson, java.sql.Types.OTHER)
                    .addValue("occurredAt", java.sql.Timestamp.from(occurredAt))
                    .addValue("seq", seq)
                    .addValue("prevHash", prevHash)
                    .addValue("eventHash", eventHash)
            )
        } catch (e: Exception) {
            log.error("failed to seal connector audit event $action for tenant $tenantId (chain may now be broken)", e)
        }
    }
}
