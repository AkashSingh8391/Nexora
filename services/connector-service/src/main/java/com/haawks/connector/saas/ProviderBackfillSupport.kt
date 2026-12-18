package com.haawks.connector.saas

import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.spi.SourceConnector
import com.haawks.connector.store.ConnectionStore
import com.haawks.connector.registry.ScopeCodec
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/**
 * The provider-specific backfill support (PRD §6.6 + §6.4) that runs AROUND
 * the durable document walk, not inside it — the two provider behaviours
 * that are NOT a per-item document capture:
 *
 *  - [provisionClientFiles] — §6.6 "client files are created for every
 *    contact in the connected Xero BEFORE document backfill begins". The
 *    [ClientFileProvisioner] walks [SourceConnector.fetchContacts] and
 *    creates a party+file per contact (idempotent).
 *
 *  - [recordEvents] — §6.4 "connector events in a standard schema: invoice
 *    status changes (Xero) at minimum". The [SourceConnector.pollEvents]
 *    walk feeds the [ConnectorEventStore] (de-duplicated by
 *    (firm, event_key); a re-poll is not stored twice).
 *
 * Both run under the acting firm's [TenantContext] (the caller binds it —
 * the same seam the document walk and the audit recorder use), so every
 * write is RLS-scoped on Postgres and WHERE-scoped on the H2 mirror. The
 * provider is resolved through the registry + the firm's stored consented
 * scope (the [ConnectionStore] row re-read at call time) — the SAME source
 * the durable drain re-reads, so a crashed backfill resumes on the firm's
 * current consent, not a stale in-request value.
 */
@Service
class ProviderBackfillSupport(
    private val provisioner: ClientFileProvisioner,
    private val eventStore: ConnectorEventStore,
    private val connections: ConnectionStore,
    private val registry: com.haawks.connector.registry.ConnectorRegistry,
    private val props: ConnectorProperties
) {
    private val log = LoggerFactory.getLogger(ProviderBackfillSupport::class.java)

    /** §6.6: the contact-first step. Returns the "clients created" count
     *  the backfill summary reports. A source with no contact list (Drive /
     *  Dropbox / M365 — §6.3 "file capture only") is a clean no-op (0
     *  created), not an error: only Xero (§6.2) exposes the contact list. */
    fun provisionClientFiles(tenantId: UUID, firmId: UUID, sourceType: String): Int {
        val connector = registry.get(sourceType)
        val scope = consentedScope(firmId, sourceType)
        return withFirm(tenantId, firmId) {
            val result = provisioner.provision(tenantId, firmId, sourceType, connector, scope)
            result.created
        }
    }

    /** §6.4: poll the provider's event stream since [since] and record the
     *  standard events (the Xero invoice-status minimum). Returns the NEW
     *  event count (a re-poll that re-sees the same events records 0). */
    fun recordEvents(tenantId: UUID, firmId: UUID, sourceType: String, since: Instant): Int {
        val connector = registry.get(sourceType)
        val scope = consentedScope(firmId, sourceType)
        return withFirm(tenantId, firmId) {
            val events = walkEvents(connector, scope, since)
            eventStore.record(tenantId, firmId, sourceType, events)
        }
    }

    /** The walk half of [recordEvents] (exposed for the facade's poll
     *  report): every page's events, until the cursor is null. An EVENT
     *  [SourceConnector.SourceItem] carries the provider's standard event
     *  envelope in its [SourceConnector.SourceItem.detail] (§6.4); the
     *  kind is read back from that envelope (the provider's own `kind`
     *  field, e.g. Xero's "invoice.status"). */
    fun walkEvents(connector: SourceConnector, scope: SourceConnector.Scope, since: Instant): List<SourceConnector.ConnectorEvent> {
        val out = mutableListOf<SourceConnector.ConnectorEvent>()
        var cursor: String? = null
        do {
            val page = connector.pollEvents(scope, since, cursor)
            for (item in page.items) {
                if (item.kind != SourceConnector.SourceItem.Kind.EVENT) continue
                out += SourceConnector.ConnectorEvent(
                    eventId = item.sourceRecordId,
                    kind = (item.detail["kind"] as? String) ?: item.name,
                    subject = item.name,
                    occurredAt = item.lastModified ?: Instant.now(),
                    detail = item.detail,
                )
            }
            cursor = page.nextCursor
        } while (cursor != null)
        return out
    }

    /** The firm's consented scope for [sourceType] (the connection row
     *  re-read at call time; a no-connection firm is an empty scope — the
     *  provider's own defaults apply). */
    private fun consentedScope(firmId: UUID, sourceType: String): SourceConnector.Scope {
        val conn = connections.get(firmId, sourceType)
        return if (conn == null) SourceConnector.Scope()
        else ScopeCodec.decode(conn.scope)
    }

    private inline fun <T> withFirm(tenantId: UUID, firmId: UUID, block: () -> T): T {
        TenantContext.set(tenantId.toString(), firmId.toString())
        return try {
            block()
        } finally {
            TenantContext.clear()
        }
    }
}
