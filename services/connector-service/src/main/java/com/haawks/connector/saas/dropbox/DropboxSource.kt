package com.haawks.connector.saas.dropbox

import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.registry.CredentialResolver
import com.haawks.connector.saas.AbstractProviderSource
import com.haawks.connector.saas.ProviderHttpClient
import com.haawks.connector.saas.ProviderHttpException
import com.haawks.connector.saas.ProviderToken
import com.haawks.connector.saas.SaasJson
import com.haawks.connector.spi.SourceConnector
import com.haawks.connector.spi.SourceConnector.Scope
import com.haawks.connector.spi.SourceConnector.SourceItem
import java.time.Instant

/**
 * Dropbox — PRD §6.3: read-only OAuth, folder selection, near-real-time
 * capture (polling fallback), the same backfill as §6.6. Original Dropbox
 * paths are preserved in provenance and used as classification hints.
 *
 * Endpoints (overridable in [ConnectorProperties.SaasProps]): the LIST
 * surface is the `api` base (`/2/files/list_folder` — the provider's own
 * folder walk, paged by the `cursor` token); the FETCH surface is the
 * `content` base (`/2/files/download` — Dropbox splits its metadata and
 * content hosts, so the base is chosen per call).
 *
 * The consented root is a Dropbox `path` (e.g. `/Firm Files/Invoices`);
 * the date-range (§6.6) is the `since` stamp (a provider-side change
 * cursor the walk re-bounds on re-drive). READ-ONLY by construction
 * (inherited from the SPI, §6.9).
 */
class DropboxSource(
    http: ProviderHttpClient,
    resolver: CredentialResolver,
    props: ConnectorProperties,
) : AbstractProviderSource(
    http = http,
    resolver = resolver,
    props = props,
    provider = "dropbox",
    sourceType = SOURCE_TYPE
) {

    companion object {
        const val SOURCE_TYPE = "dropbox"
    }

    override fun baseUrl(): String = props.saas.dropboxApiBase

    /** The CONTENT host (Dropbox splits metadata + content). */
    private val contentBase: String get() = props.saas.dropboxContentBase

    override fun authHeaders(token: ProviderToken): Map<String, String> =
        mapOf(
            "Authorization" to "Bearer ${token.accessToken}",
            "Content-Type" to "application/json",
        )

    override fun verifyAuth(token: ProviderToken, scope: Scope): SourceConnector.AuthResult {
        // A 1-page list_folder on the consented root proves the token can
        // READ the tree (the consent check). An empty root is fine (a new
        // folder); a 401/403 is the §6.5 terminal "reconnect" signal.
        val root = scope.root?.takeIf { it.isNotBlank() } ?: ""
        val body = """{"path":${Json.quote(root)}}""".toByteArray()
        val res = http.call("POST", joinUrl(baseUrl(), "2/files/list_folder"), authHeaders(token), emptyMap(), body)
        when {
            res.status in 200..299 -> {
                val node = SaasJson.parse(res.text())
                val label = node?.path("metadata")?.path("name")?.asText(null)
                return SourceConnector.AuthResult.Ok(
                    sourceDisplayName = label?.let { "Dropbox ($it)" } ?: "Dropbox",
                    reachableAt = Instant.now(),
                    capabilities = listOf("documents:read", "backfill:read")
                )
            }
            res.status in 400..499 ->
                return SourceConnector.AuthResult.Failure(
                    "dropbox rejected the consented root '${Json.quote(root)}' (HTTP ${res.status}) — reconnect with a valid folder path",
                    retryable = res.status == 429
                )
            else ->
                return SourceConnector.AuthResult.Failure("dropbox probe failed (HTTP ${res.status})", retryable = res.status >= 500)
        }
    }

    override fun listItems(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page {
        // The page token (the [SourceConnector]'s `cursor` arg) is the
        // provider's own `cursor` field — a walk re-enters where it left
        // off (a crashed backfill resume, §6.6). The consented root is the
        // original source path remains the boundary for recursive discovery.
        val root = scope.root?.takeIf { it.isNotBlank() } ?: ""
        val req = cursor
            ?.let { """{"cursor":${Json.quote(it)}}""" }
            ?: """{"path":${Json.quote(root)},"recursive":true}"""
        val body = req.toByteArray()
        val endpoint = if (cursor == null) "2/files/list_folder" else "2/files/list_folder/continue"
        val res = http.call("POST", joinUrl(baseUrl(), endpoint), authHeaders(token), emptyMap(), body)
        if (res.status !in 200..299) throw ProviderHttpException(provider, res.status, "${res.status} POST files/list_folder")

        val node = SaasJson.parse(res.text()) ?: return SourceConnector.Page(emptyList(), null)
        val out = mutableListOf<SourceConnector.SourceItem>()
        node.path("entries").forEach { entry ->
            val pathLower = entry.path("path_lower").asText("")
            val name = entry.path("name").asText(pathLower)
            // Only regular files can be captured.
            val tag = entry.path(".tag").asText("")
            if (tag != "file" || pathLower.isBlank()) return@forEach
            // The extension filter (§6.3 "sensible defaults"): a non-empty
            // fileTypes set narrows the walk to the consented extensions.
            val ext = name.substringAfterLast('.', "").lowercase()
            if (scope.fileTypes.isNotEmpty() && ext !in scope.fileTypes) return@forEach
            val size = entry.path("size").takeIf { it.isNumber }?.asLong()
            val lastMod = entry.path("server_modified").asText(null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
            out += SourceConnector.SourceItem(
                sourceRecordId = pathLower, // the stable path-key (§6.3 provenance)
                itemKey = pathLower,
                name = name,
                mimeType = null,
                sizeBytes = size,
                // §6.3 "original Dropbox paths are preserved in provenance":
                // the provider's own path is the classification hint.
                originalPath = "dropbox:$pathLower",
                lastModified = lastMod,
                kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
        }
        val nextCursor = node.path("cursor").takeIf { !it.isNull }?.asText(null)
        val more = node.path("has_more").asBoolean(false)
        return SourceConnector.Page(out, if (more) nextCursor else null)
    }

    override fun fetchDocument(token: ProviderToken, item: SourceItem): SourceConnector.FetchedDocument {
        // Content endpoints expect an ASCII JSON argument header and an empty POST.
        val path = item.itemKey
        val arg = """{"path":${Json.quote(path)}}""".map {
            if (it.code >= 127) "\\u%04x".format(it.code) else it.toString()
        }.joinToString("")
        val headers = authHeaders(token) - "Content-Type" + ("Dropbox-API-Arg" to arg)
        val res = http.call("POST", joinUrl(contentBase, "2/files/download"), headers, emptyMap(), null)
        when {
            res.status in 200..299 ->
                return SourceConnector.FetchedDocument(
                    bytes = res.body,
                    mimeType = item.mimeType,
                    sourceRecordId = item.sourceRecordId,
                    originalPath = item.originalPath,
                )
            res.status == 409 ->
                // The provider's "file modified since walk" — a retryable
                // (re-drive re-fetches the fresh bytes; the checksum cross-
                // check verifies integrity on the re-read).
                throw ProviderHttpException(provider, 429, "dropbox file modified during fetch: $path (re-drive)")
            res.status == 404 ->
                throw IllegalArgumentException("dropbox item no longer present: $path")
            else ->
                throw ProviderHttpException(provider, res.status, "${res.status} POST files/download $path")
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private object Json {
        /** A JSON-string literal with the provider's escaping (paths and
         *  folder names may carry any of the JSON control chars). */
        fun quote(s: String): String =
            "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }
}
