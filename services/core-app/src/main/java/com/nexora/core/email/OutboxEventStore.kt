package com.nexora.core.email

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The database half of the outbox pattern for transactional email.
 *
 * [insertInvitation] runs INSIDE the caller's business transaction
 * (TeamService.addMember): the user row and its invitation event commit or
 * roll back together, so a member can never exist without its event and a
 * event can never outlive its member. The insert goes through the
 * tenant-aware connection, so the forced RLS policy (V9) scopes it to the
 * acting tenant — a cross-tenant write is impossible by construction.
 *
 * [claimBatch] / [finish] delegate to the `SECURITY DEFINER` functions
 * added in V11 (cross-tenant dispatch door — see that migration for the
 * privilege model). The claimed-at guard makes a finish a no-op when the
 * event was re-claimed mid-send, so a crashed dispatcher cannot mark an
 * in-flight event SENT after the survivor already re-dispatched it.
 */
@Component
class OutboxEventStore(
    private val jdbc: NamedParameterJdbcTemplate,
    private val props: EmailProperties
) {

    private val log = LoggerFactory.getLogger(OutboxEventStore::class.java)
    private val objectMapper = jacksonObjectMapper()

    companion object {
        const val EVENT_TYPE_TEAM_INVITATION = "team.member_invited"
        const val EVENT_TYPE_TEMP_PASSWORD = "team.temp_password_sent"
        /** P0-1: a document capture transitioned to CAPTURED (Kafka outbox, not SMTP). */
        const val EVENT_TYPE_DOCUMENT_CAPTURED = "document.captured"
        const val AGGREGATE_USER = "user"
        const val AGGREGATE_DOCUMENT = "document"
    }

    /**
     * Enqueue an invitation email for [userId]. The partial-unique index
     * (V11) makes a second live event for the same (event_type,
     * aggregate_id) impossible — delivery is idempotent per member.
     */
    fun insertInvitation(
        userId: UUID,
        toEmail: String,
        staffName: String?,
        firmName: String,
        roleName: String,
        invitationToken: String? = null
    ) {
        val tenant = TenantContext.tenantId() ?: throw IllegalStateException("Missing tenant context")
        val payload = mapOf(
            "to" to toEmail,
            "staffName" to staffName,
            "firmName" to firmName,
            "roleName" to roleName,
            "invitationToken" to invitationToken,
            "appBaseUrl" to props.email.appBaseUrl
        )
        // ON CONFLICT against the partial-unique index (V11): if a live
        // event for this user already exists it is a DUPLICATE, not an error —
        // surrounding addMember transaction alive; a plain INSERT would abort
        // it on the violation.
        val inserted = jdbc.update(
            """
            INSERT INTO tenant_common.outbox_events
              (id, tenant_id, aggregate_type, aggregate_id, event_type, payload, headers,
               published, status)
            VALUES (gen_random_uuid(), :tenantId, :aggType, :aggId, :eventType,
                    :payload::jsonb, '{}'::jsonb, FALSE, 'PENDING')
            ON CONFLICT (event_type, aggregate_id)
                WHERE published = FALSE AND status NOT IN ('FAILED', 'SKIPPED')
            DO NOTHING
            """.trimIndent(),
            mapOf(
                "tenantId" to UUID.fromString(tenant),
                "aggType" to AGGREGATE_USER,
                "aggId" to userId,
                "eventType" to EVENT_TYPE_TEAM_INVITATION,
                "payload" to objectMapper.writeValueAsString(payload)
            )
        )
        if (inserted == 0) {
            log.info("Invitation event for user $userId already queued; reusing it")
        }
    }

    /**
     * P0-1: enqueue the `DOCUMENT_CAPTURED` Kafka event for a document whose
     * `document_captures` row just transitioned to CAPTURED.
     *
     * Reuse, not duplication: the row lands in the SAME `outbox_events`
     * table (V1/V11) the email outbox uses, and the SAME [OutboxDispatcher]
     * delivers it — that dispatcher routes this event type to Kafka instead
     * of SMTP. The partial-unique index `idx_outbox_unprocessed_event`
     * (V11: one unprocessed row per (event_type, aggregate_id)) makes a
     * second live event for the same document impossible, so the
     * capture→outbox hand-off is idempotent (duplicate prevention).
     *
     * The caller MUST run this inside the same transaction as the CAPTURED
     * flip (so the transition and the durable event commit together — no
     * commit→publish window). Callers pass [tenantId] explicitly (the
     * capture step runs after the upload's request-scoped context may have
     * moved on). The payload carries the P0-1 field set (stable eventId,
     * server-side tenant/firm, storageKey, sha256, contentType, fileSize,
     * capturedAt, clientFileId); the dispatcher serialises it to the
     * `DocumentCapturedEvent` wire shape for `nexora.documents.captured`.
     */
    fun insertDocumentCaptured(
        tenantId: UUID,
        documentId: UUID,
        payload: Map<String, Any?>
    ) {
        val inserted = jdbc.update(
            """
            INSERT INTO tenant_common.outbox_events
              (id, tenant_id, aggregate_type, aggregate_id, event_type, payload, headers,
               published, status)
            VALUES (gen_random_uuid(), :tenantId, :aggType, :aggId, :eventType,
                    :payload::jsonb, '{}'::jsonb, FALSE, 'PENDING')
            ON CONFLICT (event_type, aggregate_id)
                WHERE published = FALSE AND status NOT IN ('FAILED', 'SKIPPED')
            DO NOTHING
            """.trimIndent(),
            mapOf(
                "tenantId" to tenantId,
                "aggType" to AGGREGATE_DOCUMENT,
                "aggId" to documentId,
                "eventType" to EVENT_TYPE_DOCUMENT_CAPTURED,
                "payload" to objectMapper.writeValueAsString(payload)
            )
        )
        if (inserted == 0) {
            log.info("Document capture event for document $documentId already queued; reusing it")
        }
    }

    /**
     * Enqueue a temporary-password notification for [userId]. Dev-only;
     * guarded by `nexora.dev.temp-password-enabled`.
     */
    fun insertTemporaryPassword(
        userId: UUID,
        toEmail: String,
        staffName: String?,
        firmName: String,
        roleName: String,
        temporaryPassword: String
    ) {
        val tenant = TenantContext.tenantId() ?: throw IllegalStateException("Missing tenant context")
        val payload = mapOf(
            "to" to toEmail,
            "staffName" to staffName,
            "firmName" to firmName,
            "roleName" to roleName,
            "appBaseUrl" to props.email.appBaseUrl,
            "temporaryPassword" to temporaryPassword
        )
        jdbc.update(
            """
            INSERT INTO tenant_common.outbox_events
              (id, tenant_id, aggregate_type, aggregate_id, event_type, payload, headers,
               published, status)
            VALUES (gen_random_uuid(), :tenantId, :aggType, :aggId, :eventType,
                    :payload::jsonb, '{}'::jsonb, FALSE, 'PENDING')
            """.trimIndent(),
            mapOf(
                "tenantId" to UUID.fromString(tenant),
                "aggType" to AGGREGATE_USER,
                "aggId" to userId,
                "eventType" to EVENT_TYPE_TEMP_PASSWORD,
                "payload" to objectMapper.writeValueAsString(payload)
            )
        )
    }

    /**
     * Claim up to [batchSize] undispatched events across tenants (oldest
     * first). Returns claimed events; the claim has already flipped them to
     * PROCESSING inside the DB function.
     */
    // Restrict local capture workers BEFORE claiming. Never take another firm's
    // events or consume email invitations in a shared development database.
    private val localFirm = System.getenv("HAAWKS_CAPTURE_FIRM_ID")?.let(UUID::fromString)
    private val localTenant = System.getenv("HAAWKS_CAPTURE_TENANT_ID")?.let(UUID::fromString)

    fun claimBatch(batchSize: Int): List<OutboxEvent> {
        if (localFirm == null && localTenant == null) return claim(batchSize, false)
        TenantContext.set(requireNotNull(localTenant).toString(), requireNotNull(localFirm).toString())
        return try { claim(batchSize, true) } finally { TenantContext.clear() }
    }

    private fun claim(batchSize: Int, scoped: Boolean): List<OutboxEvent> {
        val sql = if (!scoped) "SELECT * FROM tenant_common.claim_outbox_events(:batchSize)" else """
            UPDATE tenant_common.outbox_events o SET status='PROCESSING', next_attempt_at=now()
            WHERE o.id IN (
                SELECT e.id FROM tenant_common.outbox_events e
                WHERE e.tenant_id=:tenant AND e.payload->>'firmId'=:firm
                  AND e.event_type=:kind AND e.published=FALSE
                  AND ((e.status IN ('PENDING','RETRY') AND (e.next_attempt_at IS NULL OR e.next_attempt_at<=now()))
                    OR (e.status='PROCESSING' AND e.next_attempt_at<now()-interval '10 minutes'))
                ORDER BY e.created_at,e.id LIMIT :batchSize FOR UPDATE SKIP LOCKED
            )
            RETURNING o.id AS event_id,o.tenant_id,o.aggregate_type,o.aggregate_id,
                      o.event_type,o.payload,o.retry_count,o.next_attempt_at AS claimed_at
        """.trimIndent()
        val rows = jdbc.query(
            sql, mapOf("batchSize" to batchSize, "tenant" to localTenant,
                "firm" to localFirm?.toString(), "kind" to EVENT_TYPE_DOCUMENT_CAPTURED)
        ) { rs, _ ->
            val payloadJson = rs.getString("payload") ?: "{}"
            @Suppress("UNCHECKED_CAST")
            val payload =
                try {
                    objectMapper.readValue(payloadJson, Map::class.java) as? Map<String, Any?> ?: emptyMap()
                } catch (e: Exception) {
                    emptyMap()
                }
            OutboxEvent(
                eventId = rs.getObject("event_id", UUID::class.java),
                tenantId = rs.getObject("tenant_id", UUID::class.java),
                aggregateType = rs.getString("aggregate_type"),
                aggregateId = rs.getObject("aggregate_id", UUID::class.java),
                eventType = rs.getString("event_type"),
                payload = payload,
                retryCount = rs.getInt("retry_count"),
                // V12 renames the 8th output column to claimed_at (next_attempt_at
                // was ambiguous with the table column inside plpgsql).
                claimedAt = rs.getObject("claimed_at", OffsetDateTime::class.java)?.toInstant()
                    ?: Instant.now()
            )
        }
        return rows
    }

    /**
     * Close out one claimed event. [claimedAt] is the claim stamp read by
     * [claimBatch]; it guards against a crashed dispatcher's late finish
     * (see the claim-stamp guard in V11's finish_outbox_event).
     */
    fun finish(event: OutboxEvent, status: String, error: String?, nextAttemptAt: Instant?) {
        // PostgreSQL void functions still return a result row, so use
        // query() instead of update() to consume the no-op result cleanly.
        jdbc.query(
            """
            SELECT tenant_common.finish_outbox_event(
                       :id,
                       :result::varchar,
                       :error::text,
                       :next::timestamptz,
                       :claimedAt::timestamptz
                   )
            """.trimIndent(),
            mapOf(
                "id" to event.eventId,
                "result" to status,
                "error" to error,
                "next" to nextAttemptAt?.let { java.sql.Timestamp.from(it) },
                "claimedAt" to event.claimedAt?.let { java.sql.Timestamp.from(it) }
            )
        ) { rs, _ -> /* consume void result row */ }
    }
}
