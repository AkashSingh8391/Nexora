package com.haawks.connector.saas

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant

/**
 * The provider credential, decoded from the sealed `credential` plaintext.
 *
 * The connect flow (admin / identity OAuth callback) supplies ONE JSON
 * object as the `credential` body; the registry seals it with
 * [com.haawks.connector.cred.CredentialEnvelope] before it touches the DB,
 * and this is the shape that single decrypt door returns. Every SaaS
 * source parses it into a [ProviderToken] once, at construction
 * ([com.haawks.connector.registry.ConnectorRegistry.buildFor]), and carries
 * the access token in-memory for its list/fetch/event calls.
 *
 * The OAuth2 DELEGATED exchange (authorization-code → access token, PKCE)
 * is an EXTERNAL dependency (PRD §6.3 "Provider verification … are
 * tracked external dependencies" — the Google/Xero/Microsoft/Dropbox
 * partner + OAuth app review). This slice is backend-only: it consumes a
 * sealed access token, verifies it against the provider, and DETECTS
 * expiry/revocation (§6.5) — a 401/403 is a terminal "reconnect" failure,
 * never a silent one.
 *
 *  - [accessToken] is the bearer the provider's read APIs accept.
 *  - [refreshToken] (optional) is carried for a later token-refresh seam;
 *    unused by this slice (the MVP surfaces expiry, it does not auto-
 *    refresh — a refresh would need the OAuth client secret the backend
 *    does not hold).
 *  - [providerTenant] is the provider's tenant/organisation/Drive id
 *    (Xero `organisationId`, M365 `tenantId`, Drive `driveId`); null for
 *    providers that scope to the token's owner (Dropbox, personal Drive).
 *  - [extras] round-trips any provider-specific key the connect flow set,
 *    so a future field needs no schema change here.
 */
data class ProviderToken(
    val provider: String,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAt: Instant? = null,
    val providerTenant: String? = null,
    val extras: Map<String, Any?> = emptyMap()
) {
    companion object {
        private val mapper = jacksonObjectMapper()

        /** Parse a sealed-then-decrypted credential JSON. A blank /
         *  malformed value is a clean null (the source reports "no
         *  credential sealed" — the reconnect path), never a crash. */
        fun parse(credentialJson: String?): ProviderToken? {
            if (credentialJson.isNullOrBlank()) return null
            val node = runCatching {
                mapper.readTree(credentialJson)
            }.getOrNull() ?: return null
            val accessToken = node.path("accessToken").takeIf { !it.isNull && it.asText().isNotBlank() }?.asText()
            if (accessToken.isNullOrBlank()) return null // no access token → not a usable credential
            return ProviderToken(
                provider = node.path("provider").asText("").ifBlank { inferProvider(credentialJson) },
                accessToken = accessToken,
                refreshToken = node.path("refreshToken").takeIf { !it.isNull }?.asText()?.ifBlank { null },
                expiresAt = node.path("expiresAt").takeIf { !it.isNull }?.asLong()?.let { Instant.ofEpochMilli(it * 1000L) },
                providerTenant = node.path("providerTenant").takeIf { !it.isNull && it.asText().isNotBlank() }?.asText(),
                extras = node.fields().asSequence().associate { (k, v) -> k to (if (v.isNull) null else v) }
            )
        }

        private fun inferProvider(json: String): String =
            when {
                "xero" in json -> "xero"
                "m365" in json || "graph" in json || "microsoft" in json -> "m365"
                "gdrive" in json || "google" in json -> "gdrive"
                "dropbox" in json -> "dropbox"
                else -> "provider"
            }
    }
}
