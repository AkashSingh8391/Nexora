package com.haawks.connector.store

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * The connection-registry data access (V32 `public.connector_connections` —
 * the firm-level, NON-tenant-RLS'd table, mirroring `roles`/`user_roles`).
 *
 * Every read and write is scoped to an explicit [firmId] — the acting firm
 * from the VERIFIED JWT (the web filter's `jwt.firm` attribute), never a
 * client-controlled header. One live row per (firm, source_type): the
 * `uq_connector_connections` constraint makes a second connect of the same
 * source an idempotent upsert, not a duplicate.
 *
 * The credential column is ONLY the [CredentialEnvelope]-style base64
 * ciphertext — this store has no knowledge of plaintext and no read path
 * returns it; [credentialFor] is the single decrypt door, used in-memory
 * at the source boundary and never logged.
 */
class ConnectionStore(
    private val jdbc: NamedParameterJdbcTemplate,
    private val credentialKey: javax.crypto.spec.SecretKeySpec?,
    private val oauth: com.haawks.connector.saas.ProviderOAuth? = null
) {
    private val mapper = jacksonObjectMapper()

    data class Connection(
        val id: UUID,
        val firmId: UUID,
        val sourceType: String,
        val sourceName: String?,
        val scope: Map<String, Any?>,
        val status: String,
        val lastSyncedAt: Instant?,
        val lastError: String?,
        val createdAt: Instant,
    )

    /** A live, consented credential for a connection (the envelope
     *  decrypted in-memory — the only place the plaintext ever exists). */
    data class ResolvedCredential(val ciphertext: String?, val plaintext: String?) {
        val hasCredential: Boolean get() = plaintext != null
    }

    companion object {
        const val STATUS_CONNECTED = "CONNECTED"
        const val STATUS_DISCONNECTED = "DISCONNECTED"
        const val STATUS_ERROR = "ERROR"

        private const val COLS =
            "id, firm_id, source_type, source_name, scope, status, " +
                "credential_envelope, last_synced_at, last_error, created_by, created_at, updated_at"

        private fun rowToConnection(
            rs: java.sql.ResultSet,
            mapper: com.fasterxml.jackson.databind.ObjectMapper
        ): Pair<Connection, String?> {
            @Suppress("UNCHECKED_CAST")
            val scope = runCatching {
                mapper.readValue(rs.getString("scope") ?: "{}", Map::class.java) as? Map<String, Any?>
            }.getOrNull() ?: emptyMap()
            // id + firm_id are NOT NULL in both DDLs → the read is total.
            val id = UuidBinds.read(rs, "id")
                ?: throw IllegalStateException("connector connection row with null id")
            val firmId = UuidBinds.read(rs, "firm_id")
                ?: throw IllegalStateException("connector connection row with null firm_id")
            return Pair(
                Connection(
                    id = id,
                    firmId = firmId,
                    sourceType = rs.getString("source_type"),
                    sourceName = rs.getString("source_name"),
                    scope = scope,
                    status = rs.getString("status"),
                    lastSyncedAt = rs.getTimestamp("last_synced_at")?.toInstant(),
                    lastError = rs.getString("last_error"),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                ),
                rs.getString("credential_envelope")
            )
        }

        private fun scopeJson(scope: Map<String, Any?>?, mapper: com.fasterxml.jackson.databind.ObjectMapper): String =
            mapper.writeValueAsString(scope ?: emptyMap<String, Any?>())
    }

    /** The firm's live connections, newest first (the status view). No
     *  credential column is returned here — the status surface never
     *  carries ciphertext. */
    fun listForFirm(firmId: UUID): List<Connection> =
        jdbc.query(
            "SELECT $COLS FROM public.connector_connections WHERE firm_id = :firm ORDER BY created_at DESC",
            MapSqlParameterSource().addValue("firm", firmId),
            { rs, _ -> rowToConnection(rs, mapper).first }
        )

    fun get(firmId: UUID, sourceType: String): Connection? =
        jdbc.query(
            "SELECT $COLS FROM public.connector_connections WHERE firm_id = :firm AND source_type = :type",
            MapSqlParameterSource().addValue("firm", firmId).addValue("type", sourceType),
            { rs, _ -> rowToConnection(rs, mapper).first }
        ).firstOrNull()

    /**
     * Register or refresh a connection (connect / reconnect). Idempotent
     * per (firm, source_type): a second connect UPDATEs the existing row
     * (new scope / credential / status) rather than inserting a duplicate.
     *
     * [ciphertext] is the sealed credential envelope (or null when the
     * source has no provider credential — a local folder has none; a SaaS
     * connector's token is always sealed before it reaches this call).
     * When the deployment has no sealing key, [credentialKey] is null and a
     * plaintext token is REFUSED (returned as a [ConnectResult] error, not
     * stored) — a plaintext fallback would defeat the envelope.
     */
    fun connect(
        firmId: UUID,
        sourceType: String,
        sourceName: String?,
        scope: Map<String, Any?>,
        credential: String?,
        actorUserId: String?
    ): ConnectResult {
        val existing = get(firmId, sourceType)
        val envelope = when {
            credential.isNullOrBlank() -> null // no provider credential to seal
            credentialKey == null ->
                return ConnectResult.Rejected(
                    "connector credential sealing is not configured on this deployment " +
                        "(CONNECTOR_CREDENTIAL key missing) — refusing to store a plaintext token"
                )
            else -> com.haawks.connector.cred.CredentialEnvelope.seal(credentialKey, credential)
        }

        if (existing != null) {
            jdbc.update(
                """
                UPDATE public.connector_connections
                SET source_name = :name, scope = :scope,
                    credential_envelope = :env, status = :status,
                    last_error = NULL, updated_at = NOW()
                WHERE id = :id
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("name", sourceName)
                    .addValue("scope", scopeJson(scope, mapper), java.sql.Types.OTHER)
                    .addValue("env", envelope)
                    .addValue("status", STATUS_CONNECTED)
                    .addValue("id", existing.id)
            )
            // The upsert path: a consent record already existed for this
            // (firm, source type) — this call refreshed it (a reconnect /
            // re-scope), regardless of the row's prior status.
            return ConnectResult.Connected(existing.id, reconnected = true)
        }

        val id = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO public.connector_connections
              (id, firm_id, source_type, source_name, scope, status,
               credential_envelope, created_by, created_at, updated_at)
            VALUES
              (:id, :firm, :type, :name, :scope, :status, :env,
               :by, NOW(), NOW())
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("firm", firmId)
                .addValue("type", sourceType)
                .addValue("name", sourceName)
                .addValue("scope", scopeJson(scope, mapper), java.sql.Types.OTHER)
                .addValue("status", STATUS_CONNECTED)
                .addValue("env", envelope)
                .addValue("by", UuidBinds.bind(actorUserId))
        )
        return ConnectResult.Connected(id, reconnected = false)
    }

    /**
     * Firm revocation of consent: the connection is DISCONNECTED and its
     * credential is WIPED (the source must no longer be reachable, so the
     * token is destroyed, not just flagged). The row stays as history
     * (the status view + audit trail both read it); a reconnect re-seals
     * a fresh credential.
     */
    fun disconnect(firmId: UUID, sourceType: String, actorUserId: String?): Boolean {
        val n = jdbc.update(
            """
            UPDATE public.connector_connections
            SET status = :status, credential_envelope = NULL, last_error = NULL, updated_at = NOW()
            WHERE firm_id = :firm AND source_type = :type AND status <> :dis
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("status", STATUS_DISCONNECTED)
                .addValue("dis", STATUS_DISCONNECTED)
                .addValue("firm", firmId)
                .addValue("type", sourceType)
        )
        return n > 0
    }

    /** A source-probe failure lands here (status → ERROR, backoff applies;
     *  the row stays so the next probe / reconnect can clear it). */
    fun recordProbeError(firmId: UUID, sourceType: String, reason: String) {
        jdbc.update(
            """
            UPDATE public.connector_connections
            SET status = :err, last_error = :err2, updated_at = NOW()
            WHERE firm_id = :firm AND source_type = :type AND status = :connected
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("err", STATUS_ERROR)
                .addValue("err2", reason.take(500))
                .addValue("firm", firmId)
                .addValue("type", sourceType)
                .addValue("connected", STATUS_CONNECTED)
        )
    }

    fun recordSync(firmId: UUID, sourceType: String, at: Instant = Instant.now()) {
        jdbc.update(
            """
            UPDATE public.connector_connections
            SET last_synced_at = :at, status = :connected, last_error = NULL, updated_at = NOW()
            WHERE firm_id = :firm AND source_type = :type
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("at", Timestamp.from(at))
                .addValue("connected", STATUS_CONNECTED)
                .addValue("firm", firmId)
                .addValue("type", sourceType)
        )
    }

    /**
     * The single decrypt door (in-memory only, at the source boundary).
     * A DISCONNECTED row has no credential (it was wiped on disconnect)
     * — callers must treat [ResolvedCredential.hasCredential] = false as a
     * "reconnect first" signal, not an error to retry.
     */
    @Synchronized
    fun credentialFor(firmId: UUID, sourceType: String): ResolvedCredential {
        val (conn, ciphertext) = jdbc.query(
            "SELECT $COLS FROM public.connector_connections WHERE firm_id = :firm AND source_type = :type",
            MapSqlParameterSource().addValue("firm", firmId).addValue("type", sourceType),
            { rs, _ -> rowToConnection(rs, mapper) }
        ).firstOrNull() ?: return ResolvedCredential(null, null)
        if (ciphertext == null) return ResolvedCredential(null, null)
        val key = credentialKey ?: return ResolvedCredential(ciphertext, null)
        val plain = com.haawks.connector.cred.CredentialEnvelope.open(key, ciphertext)
            .fold(
                onSuccess = { it },
                onFailure = { null } // a foreign-key open is a clean "no credential"
            )
        if (plain == null || oauth == null || !plain.contains("\"oauthProvider\"")) return ResolvedCredential(ciphertext, plain)
        val fresh = oauth.refresh(sourceType, plain)
        if (fresh == plain) return ResolvedCredential(ciphertext,plain)
        val sealed = com.haawks.connector.cred.CredentialEnvelope.seal(key, fresh)
        val updated = jdbc.update(
            "UPDATE public.connector_connections SET credential_envelope = :newValue, updated_at = NOW() " +
                "WHERE id = :id AND firm_id = :firm AND credential_envelope = :previous",
            mapOf("newValue" to sealed, "previous" to ciphertext, "id" to conn.id, "firm" to firmId)
        )
        check(updated == 1) { "Connection changed. Please retry." }
        return ResolvedCredential(sealed, fresh)
    }
}

/** The outcome of a [ConnectionStore.connect] call. */
sealed class ConnectResult {
    data class Connected(val connectionId: UUID, val reconnected: Boolean) : ConnectResult()
    data class Rejected(val reason: String) : ConnectResult()
}
