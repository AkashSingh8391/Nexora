package com.haawks.connector.saas.gdrive

import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.registry.CredentialResolver
import com.haawks.connector.saas.AbstractProviderSource
import com.haawks.connector.saas.ProviderHttpClient
import com.haawks.connector.saas.ProviderToken
import com.haawks.connector.saas.SaasJson
import com.haawks.connector.spi.SourceConnector
import com.haawks.connector.spi.SourceConnector.Scope
import com.haawks.connector.spi.SourceConnector.SourceItem
import java.time.Instant

/**
 * Google Drive — PRD §6.3: read-only OAuth, folder selection, near-real-time
 * capture (polling fallback), the same backfill as §6.6. File capture only
 * (Gmail is explicitly out of scope this release — §6.3 "Google Drive is
 * file capture only; Gmail is out of scope").
 *
 * Endpoints (overridable in [ConnectorProperties.SaasProps] so tests point
 * the walk at a mock and a VPC egress redirects the base):
 *  - probe      : `GET /about` (the token can READ the Drive)
 *  - list       : `GET /files?q=…&fields=nextPageToken,files(…)` — the
 *                 consented root (a Drive file id) is the `in parents`
 *                 bound; the `since` date-range (§6.6) is the `modifiedTime`
 *                 bound; the `fileTypes` filter is the `mimeType` bound
 *  - fetch      : `GET /files/{id}?alt=media`
 *
 * The ORIGINAL PATH is preserved in the item's provenance (the drive file
 * name + its id, the §6.3 "Original Drive paths are preserved in provenance
 * and used as classification hints" line). READ-ONLY by construction
 * (inherited from the SPI, §6.9).
 */
class GoogleDriveSource(
    http: ProviderHttpClient,
    resolver: CredentialResolver,
    props: ConnectorProperties,
) : AbstractProviderSource(
    http = http,
    resolver = resolver,
    props = props,
    provider = "gdrive",
    sourceType = SOURCE_TYPE
) {

    companion object {
        const val SOURCE_TYPE = "googledrive"
        private const val FIELDS = "nextPageToken,files(id,name,mimeType,size,sha256Checksum,modifiedTime)"
    }

    override fun baseUrl(): String = props.saas.googleDriveBase

    override fun authHeaders(token: ProviderToken): Map<String, String> =
        mapOf("Authorization" to "Bearer ${token.accessToken}")

    override fun verifyAuth(token: ProviderToken, scope: Scope): SourceConnector.AuthResult {
        // /about returns the Drive owner's descriptor — a live 200 proves
        // the token can READ the Drive (the consent check).
        val json = get(token, "about", query = mapOf("fields" to "user(displayName)"))
        if (json.isBlank() || !json.startsWith("{")) {
            return SourceConnector.AuthResult.Failure("gdrive probe returned an unexpected payload", retryable = true)
        }
        val displayName = SaasJson.parse(json)?.path("user")?.path("displayName")?.asText(null)
        return SourceConnector.AuthResult.Ok(
            sourceDisplayName = displayName?.let { "Google Drive ($it)" } ?: "Google Drive",
            reachableAt = Instant.now(),
            capabilities = listOf("documents:read", "backfill:read")
        )
    }

    override fun listItems(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page {
        // The query bound (§6.6 "scoped by date range/folders" + §6.3
        // "folder selection"): the consented root is a Drive file id; the
        // `since` is the date-range lower bound; the `fileTypes` set is the
        // mimeType allow-list. The consent root defaults to the Drive root
        // (id `root`).
        val root = scope.root?.takeIf { it.isNotBlank() } ?: "root"
        require(root.matches(Regex("[A-Za-z0-9_-]+"))) { "Choose a Drive folder ID" }
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(root to "drive/$root")
        val visited = mutableSetOf<String>()
        val items = mutableListOf<SourceConnector.SourceItem>()
        while (pending.isNotEmpty()) {
            val (parent, path) = pending.removeFirst()
            if (!visited.add(parent)) continue
            var page = if (parent == root) cursor else null
            val tokens = mutableSetOf<String>()
            do {
                val query = linkedMapOf("q" to "'$parent' in parents and trashed=false",
                    "fields" to FIELDS, "pageSize" to "1000")
                page?.let { check(tokens.add(it)) { "Repeated Drive page" }; query["pageToken"] = it }
                val node = checkNotNull(SaasJson.parse(get(token, "files", query = query)))
                for (file in node.path("files")) {
                    val id = file.path("id").asText("")
                    if (!id.matches(Regex("[A-Za-z0-9_-]+"))) continue
                    val name = file.path("name").asText(id)
                    val safe = name.replace("%", "%25").replace("/", "%2F")
                    val mime = file.path("mimeType").asText("")
                    if (mime == "application/vnd.google-apps.folder") {
                        // Names need not be unique. Keep consent tied to the actual folder.
                        pending.add(id to "$path/$safe [$id]")
                        continue
                    }
                    if (mime == "application/vnd.google-apps.shortcut") continue
                    val modified = runCatching { Instant.parse(file.path("modifiedTime").asText()) }.getOrNull()
                    if (scope.since?.let { modified == null || modified < it } == true) continue
                    if (scope.fileTypes.isNotEmpty() && name.substringAfterLast('.', "").lowercase() !in scope.fileTypes) continue
                    items += SourceConnector.SourceItem(
                        sourceRecordId = id, itemKey = id, name = name, mimeType = mime,
                        sizeBytes = file.path("size").asText("").toLongOrNull(),
                        originalPath = "$path/$safe", lastModified = modified,
                        detail = mapOf("sha256" to file.path("sha256Checksum").asText(null)),
                        kind = SourceConnector.SourceItem.Kind.DOCUMENT
                    )
                }
                page = node.path("nextPageToken").asText("").ifBlank { null }
            } while (page != null)
        }
        return SourceConnector.Page(items, null)
    }

    override fun fetchDocument(token: ProviderToken, item: SourceItem): SourceConnector.FetchedDocument {
        val bytes = getContent(token, "files/${item.sourceRecordId}", query = mapOf("alt" to "media"))
        return SourceConnector.FetchedDocument(
            bytes = bytes,
            mimeType = item.mimeType,
            sourceRecordId = item.sourceRecordId,
            originalPath = item.originalPath,
        )
    }

    /** Drive exposes no separate contact list (§6.3 is file capture only)
     *  — the inherited empty-page default is the honest answer. */
}
