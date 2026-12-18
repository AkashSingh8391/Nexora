package com.haawks.connector.saas

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.connector.spi.SourceConnector
import com.haawks.connector.store.UuidBinds
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID

/**
 * The §6.4 connector-event landing: the standard event schema (event id,
 * kind, subject, occurred-at, detail) persisted to
 * `tenant_common.connector_provider_events` with a per-firm idempotency
 * key (firm_id, event_key). A re-polled Xero invoice status is NOT stored
 * twice — the same "be de-duplicated" posture as §6.8 applied to events.
 *
 * The §6.4 "the schema shall accommodate filing events and deadlines for
 * future connectors without change" is the free-form `kind` + `detail`
 * columns: a new event type is a new `kind` string + a `detail` envelope,
 * no DDL. The minimum this release records is the Xero invoice status.
 */
@Component
class ConnectorEventStore(private val jdbc: NamedParameterJdbcTemplate) {
    private val log = LoggerFactory.getLogger(ConnectorEventStore::class.java)
    private val mapper = jacksonObjectMapper()

    /** Record [events] for the firm; returns how many were NEW (the
     *  de-dup count: a re-poll records the event ONCE, the rest match the
     *  existing (firm, event_key) rows and are not re-inserted). */
    fun record(
        tenantId: UUID,
        firmId: UUID,
        sourceType: String,
        events: List<SourceConnector.ConnectorEvent>
    ): Int {
        var new = 0
        for (e in events) {
            val eventKey = "${sourceType}:${e.eventId}"
            val already = jdbc.query(
                """
                SELECT 1 FROM tenant_common.connector_provider_events
                WHERE firm_id = :firm AND event_key = :key
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("firm", firmId)
                    .addValue("key", eventKey),
            ) { _, _ -> 1 }
            if (already.isEmpty()) {
                val detailJson = mapper.writeValueAsString(e.detail)
                jdbc.update(
                    """
                    INSERT INTO tenant_common.connector_provider_events
                      (id, tenant_id, firm_id, event_key, kind, subject, occurred_at, detail)
                    VALUES (:id, :tid, :fid, :key, :kind, :subject, :at, :detail)
                    """.trimIndent(),
                    MapSqlParameterSource()
                        .addValue("id", UUID.randomUUID())
                        .addValue("tid", tenantId)
                        .addValue("fid", firmId)
                        .addValue("key", eventKey)
                        .addValue("kind", e.kind.take(100))
                        .addValue("subject", e.subject?.take(255))
                        .addValue("at", java.sql.Timestamp.from(e.occurredAt))
                        .addValue("detail", detailJson),
                )
                new++
            }
        }
        if (new > 0) log.info("events: firm $firmId $sourceType recorded $new new event(s)")
        return new
    }
}
