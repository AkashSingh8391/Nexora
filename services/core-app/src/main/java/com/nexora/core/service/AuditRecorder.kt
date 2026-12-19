package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.shared.audit.AuditChain
import com.nexora.shared.audit.AuditHashing
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Writes core-app security events into the SAME tamper-evident chain as
 * identity-service (shared table + shared AuditHashing), so one tenant has a
 * single ordered, hash-linked audit trail across both services.
 *
 * The per-tenant chain head is read under an in-JVM lock and committed in a
 * single INSERT that carries the computed previous_hash + event_hash; the
 * DB unique index on (tenant_id, chain_seq) is the cross-JVM backstop.
 */
@Service
class AuditRecorder(private val jdbc: NamedParameterJdbcTemplate) {

    private val log = LoggerFactory.getLogger(AuditRecorder::class.java)
    private val objectMapper = jacksonObjectMapper()

    object Actions {
        const val RBAC_DENIED = "security.rbac_denied"
        const val TEAM_MEMBER_ADDED = "team.member_added"
        const val TEAM_ROLE_CHANGED = "team.role_changed"
        const val TEAM_PASSWORD_SET = "team.password_set"
        const val DEVICE_ENROLLED = "device.enrolled"
        const val DEVICE_REVOKED = "device.revoked"
        const val CLIENT_FILE_GRANTED = "client_file.granted"
        const val CLIENT_FILE_GRANT_REVOKED = "client_file.grant_revoked"
        const val CLIENT_FILE_GRANT_UPDATED = "client_file.grant_updated"
        const val WORK_GROUP_CREATED = "work_group.created"
        const val WORK_GROUP_DELETED = "work_group.deleted"
        const val WORK_GROUP_ARCHIVED = "work_group.archived"
        const val WORK_GROUP_REOPENED = "work_group.reopened"
        const val WORK_GROUP_MEMBER_ADDED = "work_group.member_added"
        const val WORK_GROUP_MEMBER_REMOVED = "work_group.member_removed"
        const val TASK_CREATED = "task.created"
        const val TASK_UPDATED = "task.updated"
        const val MFA_ENFORCED = "security.mfa_enforced"
        const val EVIDENCE_EXPORTED = "evidence.exported"
        const val PLATFORM_FIRM_APPROVED = "platform.firm_approved"
        const val TEAM_MEMBER_DEACTIVATED = "team.member_deactivated"
        const val TEAM_MEMBER_REINSTATED = "team.member_reinstated"
        const val TEAM_MEMBER_APPROVED = "team.member_approved"
        const val TEAM_MEMBER_REJECTED = "team.member_rejected"
        const val PLATFORM_FIRM_VERIFIED = "platform.firm_verified"
        const val INVITATION_TOKEN_CREATED = "invitation.token_created"
        const val INVITATION_TOKEN_VALIDATED = "invitation.token_validated"
        const val INVITATION_TOKEN_EXPIRED = "invitation.token_expired"
        const val INVITATION_ACCEPTED = "invitation.accepted"
        const val INVITATION_OTP_SENT = "invitation.otp_sent"
        const val INVITATION_OTP_VERIFIED = "invitation.otp_verified"
        const val CLIENT_CREATED = "client.created"
        const val CLIENT_UPDATED = "client.updated"
        const val CLIENT_STATUS_CHANGED = "client.status_changed"
        const val CLIENT_ARCHIVED = "client.archived"
        const val CLIENT_RESTORED = "client.restored"
        const val CLIENT_ASSIGNED = "client.assigned"
        const val CLIENT_UNASSIGNED = "client.unassigned"
        const val DOCUMENT_UPLOADED = "document.uploaded"
        const val DOCUMENT_CAPTURED = "document.captured"
        const val DOCUMENT_CAPTURE_FAILED = "document.capture_failed"
        const val DOCUMENT_DOWNLOADED = "document.downloaded"
        const val DOCUMENT_PREVIEWED = "document.previewed"
        const val SHARE_LINK_CREATED = "share_link.created"
        const val SHARE_LINK_REVOKED = "share_link.revoked"
        const val SHARE_LINK_ACCESSED = "share_link.accessed"
        const val FOLDER_CREATED = "folder.created"
        const val FOLDER_RENAMED = "folder.renamed"
        const val FOLDER_MOVED = "folder.moved"
        const val DOCUMENT_RENAMED = "document.renamed"
        const val DOCUMENT_MOVED = "document.moved"
        const val DOCUMENT_DUPPLICATED = "document.duplicated"
        const val DOCUMENT_DELETED = "document.deleted"
        const val DOCUMENT_RESTORED = "document.restored"
        const val DOCUMENT_VERSION_RESTORED = "document.version_restored"
        const val DOCUMENT_RETENTION_SET = "document.retention_set"
    }

    private val tenantLocks = ConcurrentHashMap<UUID, Any>()

    private fun headFor(tenantId: UUID): Pair<String, Long> {
        synchronized(tenantLocks.computeIfAbsent(tenantId) { Any() }) {
            val row = jdbc.query(
                """
                SELECT chain_seq, event_hash FROM tenant_common.audit_events
                WHERE tenant_id = :tenantId AND chain_seq IS NOT NULL
                ORDER BY chain_seq DESC LIMIT 1
                """.trimIndent(),
                mapOf("tenantId" to tenantId)
            ) { rs, _ ->
                // NOTE: Postgres JDBC cannot map int8 → Long via getObject(); use getLong.
                val seq: Long = rs.getLong("chain_seq")
                val hash: String? = rs.getString("event_hash")
                Pair(seq, hash)
            }.firstOrNull()

            val seq = (row?.first ?: 0L) + 1L
            val prev = row?.second ?: AuditHashing.GENESIS
            return Pair(prev, seq)
        }
    }

    /**
     * Record a chain-linked security event for the current tenant/firm context.
     * No-op (log only) when the context is absent — a request without tenant
     * context already failed at AuthInterceptor, so there is nothing to seal.
     */
    fun record(
        action: String,
        resourceType: String,
        details: Map<String, Any?>,
        actorUserId: String?,
        actorType: String = "USER",
        resourceId: String? = null
    ) {
        val tenantStr = TenantContext.tenantId() ?: run {
            log.debug("audit record skipped: no tenant context for $action")
            return
        }
        val firmStr = TenantContext.firmId()

        val tenantId = UUID.fromString(tenantStr)
        // firm_id stays NULL when the request had no firm context (e.g. a bare
        // RBAC denial before any firm was resolved) — the FK is satisfied by NULL
        // (V4 dropped NOT NULL), and firm_id is not part of the hash pre-image.
        val (prevHash, seq) = headFor(tenantId)
        val detailsJson = objectMapper.writeValueAsString(details)
        // Hash and STORE the same moment: occurred_at = occurredAt (not NOW()),
        // pre-image carries second precision (epochSecond) — the only value
        // that round-trips Postgres timestamptz byte-identically. Truncating
        // to whole seconds makes the round-trip exact even at µs boundaries.
        val occurredAt = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)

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

        // Audit failure must never break the business request (e.g. a 403 RBAC
        // denial turning into a 500 because its own audit row failed to write).
        try {
            jdbc.update(
                """
                INSERT INTO tenant_common.audit_events
                  (id, tenant_id, firm_id, actor_user_id, actor_type, action, resource_type,
                   resource_id, details, occurred_at, chain_seq, previous_hash, event_hash)
                VALUES
                  (gen_random_uuid(), :tenantId,
                   CASE WHEN :firmId = '' THEN NULL ELSE :firmId::uuid END,
                   CASE WHEN :actorUserId = '' THEN NULL ELSE :actorUserId::uuid END,
                   :actorType, :action, :resourceType,
                   CASE WHEN :resourceId = '' THEN NULL ELSE :resourceId::uuid END,
                   :details, :occurredAt, :seq, :prevHash, :eventHash)
                """.trimIndent(),
                mapOf(
                    "tenantId" to tenantId,
                    "firmId" to (firmStr ?: ""),
                    "actorUserId" to (actorUserId ?: ""),
                    "actorType" to actorType,
                    "action" to action,
                    "resourceType" to resourceType,
                    "resourceId" to (resourceId ?: ""),
                    "details" to detailsJson,
                    "occurredAt" to java.sql.Timestamp.from(occurredAt),
                    "seq" to seq,
                    "prevHash" to prevHash,
                    "eventHash" to eventHash
                )
            )
        } catch (e: Exception) {
            log.error("failed to seal audit event $action for tenant $tenantId (chain may now be broken)", e)
        }
    }

    /** All chained events for the current tenant, ascending chain_seq. */
    fun events(limit: Int, action: String?): List<Map<String, Any?>> {
        val tenantStr = TenantContext.tenantId() ?: return emptyList()
        val tenantId = UUID.fromString(tenantStr)
        val firmStr = TenantContext.firmId()

        val params = mutableMapOf<String, Any>("tenantId" to tenantId)
        val actionFilter = if (action.isNullOrBlank()) "" else " AND action = :action"
        if (!action.isNullOrBlank()) params["action"] = action
        if (firmStr != null) {
            params["firmId"] = UUID.fromString(firmStr)
        }

        val sql = """
            SELECT id, action, resource_type, resource_id, actor_user_id, actor_type,
                   details, occurred_at, chain_seq, previous_hash, event_hash
            FROM tenant_common.audit_events
            WHERE tenant_id = :tenantId AND chain_seq IS NOT NULL${actionFilter}
            ORDER BY chain_seq DESC
            LIMIT :limit
        """.trimIndent()
        params["limit"] = limit

        return jdbc.query(sql, params) { rs, _ ->
            mapOf(
                "id" to rs.getString("id"),
                "action" to rs.getString("action"),
                "resourceType" to rs.getString("resource_type"),
                "resourceId" to rs.getObject("resource_id")?.toString(),
                "actorUserId" to rs.getObject("actor_user_id")?.toString(),
                "actorType" to rs.getString("actor_type"),
                "details" to rs.getString("details"),
                "occurredAt" to rs.getTimestamp("occurred_at").toInstant().toString(),
                "chainSeq" to rs.getLong("chain_seq"), // int8 → getLong (getObject can't map it)
                "previousHash" to rs.getString("previous_hash"),
                "eventHash" to rs.getString("event_hash")
            )
        }
    }

    /**
     * Recompute the whole tenant chain (shared AuditChain.verify) — the live
     * tamper-detection check surfaced on the admin Audit page.
     */
    fun verifyChain(): Map<String, Any?> {
        val tenantStr = TenantContext.tenantId() ?: return mapOf(
            "ok" to false, "events" to 0, "brokenAtSeq" to null, "error" to "no tenant context"
        )
        val tenantId = UUID.fromString(tenantStr)

        val rows = jdbc.query(
            """
            SELECT chain_seq, previous_hash, event_hash, action, resource_type,
                   COALESCE(resource_id::text, '') AS resource_id,
                   COALESCE(actor_user_id::text, '') AS actor_user_id,
                   actor_type, details, occurred_at
            FROM tenant_common.audit_events
            WHERE tenant_id = :tenantId AND chain_seq IS NOT NULL
            ORDER BY chain_seq ASC
            """.trimIndent(),
            mapOf("tenantId" to tenantId)
        ) { rs, _ ->
            AuditChain.Row(
                chainSeq = rs.getLong("chain_seq"), // int8 → getLong (getObject can't map it)
                previousHash = rs.getString("previous_hash"),
                eventHash = rs.getString("event_hash"),
                action = rs.getString("action"),
                resourceType = rs.getString("resource_type"),
                resourceId = rs.getString("resource_id").ifEmpty { null },
                actorUserId = rs.getString("actor_user_id").ifEmpty { null },
                actorType = rs.getString("actor_type"),
                details = rs.getString("details") ?: "{}",
                occurredEpochSec = rs.getTimestamp("occurred_at").toInstant().epochSecond
            )
        }
        val brokenAt = AuditChain.verify(rows)
        return mapOf(
            "ok" to (brokenAt == null),
            "events" to rows.size,
            "brokenAtSeq" to brokenAt
        )
    }
}
