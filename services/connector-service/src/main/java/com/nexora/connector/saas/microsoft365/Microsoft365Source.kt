package com.nexora.connector.saas.microsoft365

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.registry.CredentialResolver
import com.nexora.connector.saas.AbstractProviderSource
import com.nexora.connector.saas.ProviderHttpClient
import com.nexora.connector.saas.ProviderToken
import com.nexora.connector.saas.SaasJson
import com.nexora.connector.spi.SourceConnector
import com.nexora.connector.spi.SourceConnector.Scope
import com.nexora.connector.spi.SourceConnector.SourceItem
import java.time.Instant

/**
 * Microsoft 365 — PRD §6.1: files from a selected OneDrive / SharePoint
 * location, with include/exclude selection and sensible defaults. Delegated
 * per-user OAuth (§6.1 "the same connection powers the email workspace
 * under delegated per-user OAuth"); the READ surface here is the Drive API
 * (the mail-attachment + change-notification half is the email-workspace
 * slice 12.2, NOT this class — the §6.3 "file capture only; email is a
 * separate route" boundary, applied to M365 the same way as Drive).
 *
 * Endpoints (the deployment-overridable [ConnectorProperties.SaasProps]
 * bases keep these test-redirectable, and a VPC-egress deployment can
 * point them at a proxy):
 *  - probe / list : `GET /v1.0/me/drive/root/children` (or the consented
 *    folder id under `driveId`)
 *  - fetch        : `GET /v1.0/drives/{driveId}/items/{itemId}/content`
 *  - file types   : the `fileTypes` scope filter narrows the walk (the
 *    PRD's include/exclude selection with sensible defaults)
 *
 * The READ-ONLY boundary is inherited from the SPI (§6.9) — there is no
 * write method here; the provider's own write scopes are never requested
 * by this connector.
 */
class Microsoft365Source(
    http: ProviderHttpClient,
    resolver: CredentialResolver,
    props: ConnectorProperties,
) : AbstractProviderSource(
    http = http,
    resolver = resolver,
    props = props,
    provider = "m365",
    sourceType = SOURCE_TYPE
) {

    override fun baseUrl(): String = props.saas.m365GraphBase

    override fun authHeaders(token: ProviderToken): Map<String, String> =
        mapOf("Authorization" to "Bearer ${token.accessToken}")

    /**
     * The consent probe (§6.1 "org consent by the Firm Admin, plain-language
     * read-only consent"): the token can READ the consented Drive root.
     * A 401/403 is a terminal "reconnect"; a 404 root is a retryable
     * (the Drive may not exist yet — a new org).
     */
    override fun verifyAuth(token: ProviderToken, scope: Scope): SourceConnector.AuthResult {
        val rootId = scope.root?.takeIf { it.isNotBlank() } ?: "root"
        val path = if (rootId == "root") "me/drive/root/children" else "me/drive/items/$rootId/children"
        val json = get(token, path, query = mapOf("select" to "id,name,size"))
        val ok = json.startsWith("[") || json.startsWith("{")
        return if (ok) {
            SourceConnector.AuthResult.Ok(
                sourceDisplayName = "Microsoft 365 (OneDrive/SharePoint)",
                reachableAt = Instant.now(),
                capabilities = listOf("documents:read", "backfill:read")
            )
        } else {
            SourceConnector.AuthResult.Failure("m365 probe returned an unexpected payload", retryable = true)
        }
    }

    override fun listItems(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page {
        // Graph's pagination is the @odata.nextLink — a FULL url, not a
        // path the base joins onto. The first page is the consented root
        // ("root" = the drive root, else a consented drive-item id — the
        // include/exclude selection); every following page is the
        // provider's own nextLink, fetched as a full URL.
        val rootId = scope.root?.takeIf { it.isNotBlank() } ?: "root"
        // The nextLink is SELF-CONTAINED (its own $select + $skiptoken),
        // so the re-fetch passes no extra query — adding one would double
        // the params the provider already set.
        // Graph's OData field selector is the `$select` param (a literal
        // dollar — the `\$` escape keeps Kotlin from interpolating a
        // variable named `select`).
        val json = if (cursor == null) {
            val path = if (rootId == "root") "me/drive/root/children" else "me/drive/items/$rootId/children"
            get(token, path, query = mapOf("\$select" to "id,name,size,driveId,lastModifiedDateTime"))
        } else {
            fullUrlGet(token, cursor)
        }
        val (items, nextUrl) = decodeGraphChildren(json)
        // The fileTypes scope filter (§6.1 include/exclude with sensible
        // defaults): a non-empty set narrows the walk to the consented
        // extensions; an empty set is the "everything" default.
        val docs = items
            .filter { scope.fileTypes.isEmpty() || it.name.substringAfterLast('.', "").lowercase() in scope.fileTypes }
        return SourceConnector.Page(docs, nextUrl)
    }

    override fun fetchDocument(token: ProviderToken, item: SourceItem): SourceConnector.FetchedDocument {
        // item.sourceRecordId = the drive item id. The drive owner
        // (a OneDrive/SharePoint the consent targeted, or `me` for the
        // owner's personal OneDrive) is the first segment of the item's
        // provenance `m365/<owner>/<name>` (stamped by [listItems]) —
        // re-resolved here so a drain-time re-fetch round-trips the SAME
        // item the walk recorded (§6.4 provenance envelope).
        val drive = item.originalPath
            ?.removePrefix("m365/")
            ?.substringBefore('/')
            ?.takeIf { it.isNotBlank() }
            ?: token.providerTenant
            ?: "me"
        val bytes = getContent(token, "drives/$drive/items/${item.sourceRecordId}/content")
        return SourceConnector.FetchedDocument(
            bytes = bytes,
            mimeType = item.mimeType,
            sourceRecordId = item.sourceRecordId,
            originalPath = item.originalPath,
        )
    }

    /** Decode the Graph `children` page into source items + the nextLink
     *  (the provider's own pagination — a FULL url the walk re-fetches).
     *  Empty / malformed pages yield an empty list, never a crash. */
    private fun decodeGraphChildren(json: String): Pair<List<SourceConnector.SourceItem>, String?> {
        val root = SaasJson.parse(json) ?: return Pair(emptyList(), null)
        val values = root.path("value")
        if (!values.isArray) return Pair(emptyList(), null)
        val out = mutableListOf<SourceConnector.SourceItem>()
        values.forEach { n ->
            val id = n.path("id").asText("")
            if (id.isBlank()) return@forEach
            val name = n.path("name").asText(id)
            if (n.has("folder")) return@forEach // folders are not documents
            val driveOwner = n.path("driveId").asText("me") // "me" = the token's owner drive
            val size = n.path("size").takeIf { it.isNumber }?.asLong()
            val lastMod = n.path("lastModifiedDateTime").asText(null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
            out += SourceConnector.SourceItem(
                sourceRecordId = id,
                itemKey = id,
                name = name,
                mimeType = null,
                sizeBytes = size,
                // §6.1 provenance: the drive owner + item name is the
                // classification hint, distinct from the display name. The
                // fetch re-resolves via `drives/{owner}/items/{id}` — the
                // first segment after `m365/` is ALWAYS a drive owner
                // (never the file name), so the round-trip is unambiguous.
                originalPath = "m365/$driveOwner/$name",
                lastModified = lastMod,
                kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
        }
        val next = root.path("@odata.nextLink").takeIf { !it.isNull }?.asText(null)
        return Pair(out, next)
    }

    companion object {
        const val SOURCE_TYPE = "microsoft365"
    }
}
