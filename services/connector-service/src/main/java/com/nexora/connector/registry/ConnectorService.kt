package com.nexora.connector.registry

import com.nexora.connector.audit.ConnectorAuditRecorder
import com.nexora.connector.spi.SourceConnector
import com.nexora.connector.store.ConnectResult
import com.nexora.connector.store.ConnectionStore
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * The connection-registry operations — connect / disconnect / status —
 * the "Connector authentication/consent + Connection status" surface of
 * Sprint 5.
 *
 * Security posture (mirrors capture-service's review facade):
 *  - every call runs under a [TenantContext] bound to the acting firm's
 *    TENANT + FIRM (both from the verified JWT — the connection row is
 *    firm-level but every other table touched here, including the audit
 *    chain, is tenant-RLS'd);
 *  - the credential the firm supplies at connect is SEALED by
 *    [CredentialEnvelope] before it touches the DB; the read path
 *    ([ConnectionStore.get]) returns no credential column at all, and
 *    [ConnectionStore.credentialFor] is the single decrypt door;
 *  - every connect / disconnect / probe outcome is sealed into the
 *    shared tamper-evident audit chain (§7).
 *
 * The registry is the consent record: a DISCONNECTED connection has its
 * credential wiped, so the source is unreachable until a firm re-consents
 * (a fresh connect re-seals a credential and clears the status).
 */
@Service
class ConnectorService(
    private val store: ConnectionStore,
    private val registry: ConnectorRegistry,
    private val audit: ConnectorAuditRecorder
) {
    private val log = LoggerFactory.getLogger(ConnectorService::class.java)

    /**
     * Connect (or reconnect / re-scope) a source for the acting firm.
     *
     * The consent check runs against the source ITSELF ([SourceConnector.authenticate])
     * before the row is written: a connect the source rejects is reported,
     * not persisted as CONNECTED. For the local-folder provider that check
     * is "the consented root is a readable directory under the base"; a
     * SaaS connector would do its token handshake here.
     */
    fun connect(
        sourceType: String,
        sourceName: String?,
        scope: Map<String, Any?>,
        credential: String?,
        actorUserId: String?
    ): ConnectResult {
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val connector = registry.get(sourceType)
        val scopeView = scopeToConnectorScope(scope)

        // Consent probe BEFORE the write — the source says whether this
        // scope is reachable. A TERMINAL failure is surfaced, not stored.
        // A retryable failure still registers the consent (the firm chose
        // this source; the row records it) but lands on status ERROR, so
        // the status view + audit show the probe reason and the next
        // probe / reconnect can clear it.
        val probe = connector.authenticate(scopeView, SourceConnector.Envelope(credential.orEmpty()))
        if (probe is SourceConnector.AuthResult.Failure && !probe.retryable) {
            return ConnectResult.Rejected(probe.reason)
        }

        val result = store.connect(firmId, sourceType, sourceName, scope, credential, actorUserId)
        if (result is ConnectResult.Connected) {
            when (probe) {
                is SourceConnector.AuthResult.Ok -> store.recordSync(firmId, sourceType, probe.reachableAt)
                is SourceConnector.AuthResult.Failure ->
                    store.recordProbeError(firmId, sourceType, probe.reason)
            }
            audit.record(
                action = ConnectorAuditRecorder.Actions.CONNECTED,
                resourceType = "connector",
                details = mapOf(
                    "source_type" to sourceType,
                    "source_name" to sourceName,
                    "connection_id" to result.connectionId.toString(),
                    "reconnected" to result.reconnected,
                    "scope" to scope,
                    "probe" to (if (probe is SourceConnector.AuthResult.Ok) "ok" else "failed_retryable")
                ),
                actorUserId = actorUserId,
                resourceId = result.connectionId.toString()
            )
            log.info(
                "connector: firm $firmId ${if (result.reconnected) "reconnected" else "connected"} $sourceType " +
                    "(row ${result.connectionId}, probe ${if (probe is SourceConnector.AuthResult.Ok) "ok" else "failed-retryable"})"
            )
        }
        return result
    }

    /**
     * Revoke consent: the connection goes DISCONNECTED and its credential
     * is destroyed (not just flagged) — the source is unreachable until a
     * firm re-connects. The row remains as history.
     */
    fun disconnect(sourceType: String, actorUserId: String?): Boolean {
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val existed = store.get(firmId, sourceType) != null
        val changed = store.disconnect(firmId, sourceType, actorUserId)
        if (changed) {
            audit.record(
                action = ConnectorAuditRecorder.Actions.DISCONNECTED,
                resourceType = "connector",
                details = mapOf("source_type" to sourceType, "row_existed" to existed),
                actorUserId = actorUserId
            )
            log.info("connector: firm $firmId disconnected $sourceType (credential wiped)")
        }
        return changed
    }

    /**
     * The status view (§"Connection status"): the firm's connections with
     * their live status, last sync, and last error. No credential column
     * is read here (the status surface never carries ciphertext) — the
     * source reachability is reported from the stored state, not by
     * re-probing the source on every GET.
     */
    fun status(actorUserId: String?): List<Map<String, Any?>> {
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val rows = store.listForFirm(firmId)
        audit.record(
            action = ConnectorAuditRecorder.Actions.STATUS_PROBED,
            resourceType = "connector",
            details = mapOf("count" to rows.size),
            actorUserId = actorUserId
        )
        return rows.map { c ->
            mapOf(
                "connectionId" to c.id.toString(),
                "sourceType" to c.sourceType,
                "sourceName" to c.sourceName,
                "status" to c.status,
                "scope" to c.scope,
                "lastSyncedAt" to c.lastSyncedAt,
                "lastError" to c.lastError,
                "createdAt" to c.createdAt
            )
        }
    }

    /**
     * Probe one source now (the reconnect/error-state refresh): run the
     * consent [SourceConnector.authenticate] against the stored scope,
     * record the outcome on the row, and seal it into the audit chain.
     * Returns the fresh status.
     */
    fun probe(sourceType: String, actorUserId: String?): Map<String, Any?> {
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val conn = store.get(firmId, sourceType)
            ?: throw IllegalArgumentException("no $sourceType connection for this firm — connect it first")
        val connector = registry.get(conn.sourceType)
        val scopeView = scopeToConnectorScope(conn.scope)
        val cred = store.credentialFor(firmId, conn.sourceType)
        val result = connector.authenticate(scopeView, SourceConnector.Envelope(cred.plaintext.orEmpty()))
        when (result) {
            is SourceConnector.AuthResult.Ok -> store.recordSync(firmId, sourceType, result.reachableAt)
            is SourceConnector.AuthResult.Failure -> {
                store.recordProbeError(firmId, sourceType, result.reason)
                log.warn("connector: firm $firmId $sourceType probe failed: ${result.reason}")
            }
        }
        val after = store.get(firmId, sourceType)!!
        audit.record(
            action = ConnectorAuditRecorder.Actions.STATUS_PROBED,
            resourceType = "connector",
            details = mapOf(
                "source_type" to sourceType,
                "probe" to (if (result is SourceConnector.AuthResult.Ok) "ok" else "failed"),
                "status" to after.status
            ),
            actorUserId = actorUserId,
            resourceId = after.id.toString()
        )
        return mapOf(
            "connectionId" to after.id.toString(),
            "sourceType" to after.sourceType,
            "status" to after.status,
            "lastSyncedAt" to after.lastSyncedAt,
            "lastError" to after.lastError
        )
    }

    /** Decode a stored scope envelope (the `scope` JSONB) to the SPI view. */
    private fun scopeToConnectorScope(scope: Map<String, Any?>): SourceConnector.Scope =
        ScopeCodec.decode(scope)
}
