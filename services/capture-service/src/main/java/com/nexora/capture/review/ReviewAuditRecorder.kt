package com.nexora.capture.review

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.store.UuidBinds
import com.nexora.shared.audit.AuditHashing
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Seals review-queue decisions into the SAME shared tamper-evident audit
 * chain as core-app / identity-service (`tenant_common.audit_events`,
 * hash-linked via [AuditHashing]). One tenant has a single ordered,
 * hash-linked trail across all services — a review decision written here is
 * verifiable alongside the firm's document/permission events (§7 "Maintain
 * audit history of review decisions").
 *
 * Same pattern as core-app's `AuditRecorder`: the per-tenant chain head is
 * read under an in-JVM lock and committed in one INSERT carrying the
 * computed previous_hash + event_hash; the DB unique index on
 * (tenant_id, chain_seq) is the cross-JVM backstop.
 *
 * Portable binds: `firm_id`/`actor_user_id` are bound as real NULLs (not
 * empty strings), so the same SQL runs against Postgres (UUID columns) and
 * the H2 test mirror (VARCHAR) without a CASE hack.
 *
 * An audit write failure NEVER fails the review operation itself (the queue
 * row is the decision of record; the chain is the history) — logged, not
 * thrown.
 */
class ReviewAuditRecorder(
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) {
    object Actions {
        const val REVIEW_ENQUEUED = "document_review.enqueued"
        const val REVIEW_CLAIMED = "document_review.claimed"
        const val REVIEW_APPROVED = "document_review.approved"
        const val REVIEW_CORRECTED = "document_review.corrected"
        const val REVIEW_REJECTED = "document_review.rejected"
        const val REVIEW_DENIED = "document_review.denied"

        // Correction + filing stages (§2 / §11 / §14 audit history).
        const val METADATA_CORRECTED = "document_review.metadata_corrected"
        const val CLIENT_REASSIGNED = "document_review.client_reassigned"
        const val FILING_TRIGGERED = "document_filing.triggered"
        const val FILING_COMPLETED = "document_filing.completed"
        const val FILING_FAILED = "document_filing.failed"
        const val FILING_EXCEPTION = "document_filing.exception"
        const val FILING_RETRY = "document_filing.retried"

        // H4 bulk assignment (the batch record; the per-document decision
        // events are the individual outcomes).
        const val BULK_ASSIGNED = "document_review.bulk_assigned"
    }

    private val log = LoggerFactory.getLogger(ReviewAuditRecorder::class.java)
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
     * Seal one chained event for the acting tenant/firm. No-op when the
     * context is absent (the caller's operation would already have failed
     * closed before it got here).
     */
    fun record(
        action: String,
        resourceType: String,
        details: Map<String, Any?>,
        actorUserId: String?,
        resourceId: String? = null
    ) {
        val tenantId = TenantContext.tenantId() ?: run {
            log.debug("review audit skipped: no tenant context for $action")
            return
        }
        val firmId = TenantContext.firmId()

        val (prevHash, seq) = headFor(tenantId)
        val detailsJson = objectMapper.writeValueAsString(details)
        // Second precision, hashed-and-stored at the same moment (the
        // shared pre-image round-trips Postgres timestamptz exactly).
        val occurredAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)

        val eventHash = AuditHashing.eventHash(
            previousHash = prevHash,
            chainSeq = seq,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            actorUserId = actorUserId,
            actorType = "USER",
            details = detailsJson,
            occurredEpochSec = occurredAt.epochSecond
        )

        try {
            jdbc.update(
                "INSERT INTO tenant_common.audit_events " +
                    "(id, tenant_id, firm_id, actor_user_id, actor_type, action, resource_type, " +
                    " resource_id, details, occurred_at, chain_seq, previous_hash, event_hash) " +
                    "VALUES (:id, :tenantId, :firmId, :actor, 'USER', :action, :resourceType, " +
                    " :resourceId, :details, :occurredAt, :seq, :prevHash, :eventHash)",
                MapSqlParameterSource()
                    .addValue("id", UUID.randomUUID())
                    .addValue("tenantId", UuidBinds.bind(tenantId))
                    .addValue("firmId", UuidBinds.bind(firmId))
                    .addValue("actor", UuidBinds.bind(actorUserId))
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
            log.error(
                "failed to seal review audit event $action for tenant $tenantId (chain may now be broken)", e
            )
        }
    }

    /**
     * The firm's review-decision audit history, newest first (§5.9). Every
     * row is firm-scoped — the chain is tenant-wide, so other firms'
     * events are filtered out here (§7 "every client lookup must be
     * firm-scoped").
     */
    fun reviewHistory(firmId: String, limit: Int = 100): List<Map<String, Any?>> {
        val tenantId = TenantContext.tenantId() ?: return emptyList()
        return jdbc.query(
            "SELECT action, resource_id, actor_user_id, details, occurred_at, chain_seq, event_hash " +
                "FROM tenant_common.audit_events " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND chain_seq IS NOT NULL " +
                "AND action LIKE 'document_review.%' " +
                "ORDER BY chain_seq DESC LIMIT :limit",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId))
                .addValue("firmId", UuidBinds.bind(firmId))
                .addValue("limit", limit.coerceIn(1, 500))
        ) { rs, _ -> auditRow(rs) }
    }

    /**
     * ONE document's review/filing history, newest first (Phase 5 §5-H
     * "Retrieve review history"): the firm's sealed audit events for this
     * `resource_id`. Filing events are included — a document's "what
     * happened to it" trail is its review + filing decisions, and both are
     * sealed into the same tenant-scoped chain (the `resource_id` is the
     * document id in either case).
     */
    fun documentReviewHistory(resourceId: String, firmId: String, limit: Int = 100): List<Map<String, Any?>> {
        val tenantId = TenantContext.tenantId() ?: return emptyList()
        return jdbc.query(
            "SELECT action, resource_id, actor_user_id, details, occurred_at, chain_seq, event_hash " +
                "FROM tenant_common.audit_events " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND chain_seq IS NOT NULL " +
                "AND resource_id = :resourceId " +
                "AND (action LIKE 'document_review.%' OR action LIKE 'document_filing.%') " +
                "ORDER BY chain_seq DESC LIMIT :limit",
            MapSqlParameterSource()
                .addValue("tenantId", UuidBinds.bind(tenantId))
                .addValue("firmId", UuidBinds.bind(firmId))
                .addValue("resourceId", UuidBinds.bind(resourceId))
                .addValue("limit", limit.coerceIn(1, 500))
        ) { rs, _ -> auditRow(rs) }
    }

    private fun auditRow(rs: java.sql.ResultSet): Map<String, Any?> =
        mapOf(
            "action" to rs.getString("action"),
            "resourceId" to rs.getString("resource_id"),
            "actorUserId" to rs.getString("actor_user_id"),
            "details" to rs.getString("details"),
            "occurredAt" to rs.getTimestamp("occurred_at")?.toInstant(),
            "chainSeq" to rs.getLong("chain_seq"),
            "eventHash" to rs.getString("event_hash")
        )
}
