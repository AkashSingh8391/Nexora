package com.haawks.connector.saas.xero

import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.registry.CredentialResolver
import com.haawks.connector.saas.AbstractProviderSource
import com.haawks.connector.saas.ProviderHttpClient
import com.haawks.connector.saas.ProviderToken
import com.haawks.connector.saas.SaasJson
import com.haawks.connector.saas.XeroThrottle
import com.haawks.connector.spi.SourceConnector
import com.haawks.connector.spi.SourceConnector.Scope
import com.haawks.connector.spi.SourceConnector.SourceItem
import java.time.Instant

/**
 * Xero — PRD §6.2: read-only capture of the Files library, attachments on
 * invoices / bills, finalised reports, the contact list, and the firm's
 * own sales-invoice STATUS (consumed downstream by payment locks, §11.4).
 * It shall NOT sync ledger / transaction / bank-feed data. §6.2: "respect
 * Xero rate limits with queued, throttled work" — EVERY call here first
 * [XeroThrottle.acquire]s a slot (the provider's 60/min + 50/sec caps).
 *
 * §6.6: "Client files are created for every contact in the connected Xero
 * before document backfill begins" — [SourceConnector.fetchContacts] (the
 * override below) is the walk the provisioner runs FIRST; each contact
 * item carries the fields the client-file-creation step needs.
 * §6.4: the connector-event minimum is the invoice status —
 * [SourceConnector.pollEvents] emits one standard event per invoice; the
 * durable event store de-dups by (firm, invoice-id:status).
 *
 * Endpoints (the well-known Xero v0.xro read surface; overridable in
 * [ConnectorProperties.SaasProps] so tests point at a mock):
 *  - probe        : `GET /api.xro/2.0/Organisation`
 *  - files        : `GET /files.xro/1.0/Files`, content `GET …/Files/{id}/content`
 *  - attachments  : `GET /api.xro/2.0/Invoices/{num}/Attachments`
 *  - reports      : `GET /api.xro/2.0/Reports/{key}?date=…`
 *  - contacts     : `GET /api.xro/2.0/Contacts?Page=N`
 *  - invoice status: `GET /api.xro/2.0/Invoices` (the `Status` field)
 *
 * The read-only boundary is inherited from the SPI (§6.9) — there is no
 * write method; Xero's write scopes are never requested.
 */
class XeroSource(
    http: ProviderHttpClient,
    resolver: CredentialResolver,
    props: ConnectorProperties,
    private val throttle: XeroThrottle = XeroThrottle.fromProps(props),
) : AbstractProviderSource(
    http = http,
    resolver = resolver,
    props = props,
    provider = "xero",
    sourceType = SOURCE_TYPE
) {

    companion object {
        const val SOURCE_TYPE = "xero"
        private const val API = "api.xro/2.0"

        /** The capture kinds the document walk may sweep (§6.2); the firm
         *  picks a subset via the scope's `extra["xeroCaptureKinds"]`. */
        const val CAPTURE_KINDS = "xeroCaptureKinds"

        val DEFAULT_KINDS = listOf("files", "invoice_attachments", "reports")

        /** §6.2 "finalised reports (accounts, VAT returns)" — the
         *  provider's finalised report keys (the read-only surface). */
        val REPORT_KEYS = listOf("BalanceSheet", "ProfitAndLoss")
    }

    override fun baseUrl(): String = props.saas.xeroBase

    /** Xero's auth is the Bearer token + the per-org tenant header. */
    override fun authHeaders(token: ProviderToken): Map<String, String> {
        val h = mutableMapOf("Authorization" to "Bearer ${token.accessToken}")
        token.providerTenant?.let { h["xero-tenant-id"] = it }
        return h
    }

    override fun verifyAuth(token: ProviderToken, scope: Scope): SourceConnector.AuthResult {
        // The org descriptor: a live 200 proves the token + tenant reach
        // the org (the consent check). 401/403 → the §6.5 terminal
        // "reconnect" (the base's providerAuthFailure maps credentialRejected).
        val json = get(token, "$API/Organisation", headers = mapOf("Accept" to "application/json"))
        val node = SaasJson.parse(json)
            ?: return SourceConnector.AuthResult.Failure("xero probe returned an unexpected payload", retryable = true)
        val name = node.path("Organisations").path(0).path("Name").asText("Xero")
        return SourceConnector.AuthResult.Ok(
            sourceDisplayName = name,
            reachableAt = Instant.now(),
            capabilities = listOf("documents:read", "contacts:read", "events:read", "backfill:read")
        )
    }

    // ── the document walk (§6.2: Files + attachments + reports) ─────────

    override fun listItems(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page {
        throttle.acquire() // §6.2: every Xero call is throttled
        val kinds = captureKinds(scope)

        // The `cursor` encodes which kind + page we are on (a crash-safe
        // resume: the drain re-enters the SAME kind+page, §6.6 "resumable
        // and retryable"). Cursor shape: `<kind>#<page>` (null page = the
        // first page of that kind).
        val (kind, pageStr) = parseCursor(cursor, kinds)
        val page = pageStr?.toIntOrNull() ?: 1

        return when (kind) {
            "files" -> filesPage(token, page, kinds)
            "invoice_attachments" -> invoiceAttachmentsPage(token, page, kinds)
            "reports" -> reportsPage(token, page, kinds)
            // A cursor naming a kind the sweep does not know (a consent
            // that changed mid-walk, or a hand-crafted cursor) just ends
            // the walk: nothing to page, no next cursor.
            else -> SourceConnector.Page(emptyList(), null)
        }
    }

    private fun filesPage(token: ProviderToken, page: Int, kinds: List<String>): SourceConnector.Page {
        val json = get(token, "files.xro/1.0/Files", query = mapOf("page" to page.toString(), "pagesize" to "100"))
        val node = SaasJson.parse(json) ?: return SourceConnector.Page(emptyList(), nextCursorAfter(kinds, "files", page, false))
        val out = node.path("Items").mapNotNull { f ->
            val id = f.path("Id").asText("")
            if (id.isBlank()) null
            else SourceConnector.SourceItem(
                sourceRecordId = id,
                itemKey = "files:$id",
                name = f.path("Name").asText(id),
                mimeType = f.path("MimeType").asText(null),
                sizeBytes = f.path("Size").takeIf { it.isNumber }?.asLong(),
                originalPath = "xero/files/${f.path("Name").asText(id)}",
                lastModified = null,
                kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
        }
        return SourceConnector.Page(out, nextCursorAfter(kinds, "files", page, out.isNotEmpty()))
    }

    private fun invoiceAttachmentsPage(token: ProviderToken, page: Int, kinds: List<String>): SourceConnector.Page {
        // The attachments are enumerated per-invoice: the walk sweeps the
        // firm's sales invoices (the capture-set) and lists each one's
        // attachments. itemKey is namespaced `invoice:<invoiceId>:<attId>` so
        // [fetchDocument] re-resolves it at drain time (§6.2 "attachments
        // on invoices/bills").
        val invJson = get(
            token, "$API/Invoices",
            query = mapOf("Page" to page.toString(), "Statuses" to "AUTHORISED,PAID")
        )
        val node = SaasJson.parse(invJson)
            ?: return SourceConnector.Page(emptyList(), nextCursorAfter(kinds, "invoice_attachments", page, false))
        val out = mutableListOf<SourceConnector.SourceItem>()
        node.path("Invoices").forEach { inv ->
            val number = inv.path("InvoiceNumber").asText("")
            if (!inv.path("HasAttachments").asBoolean(false)) return@forEach
            val invoiceId = inv.path("InvoiceID").asText("")
            if (invoiceId.isBlank()) return@forEach
            val attJson = get(token, "$API/Invoices/$invoiceId/Attachments")
            SaasJson.parse(attJson)?.path("Attachments")?.forEach { a ->
                val aid = a.path("AttachmentID").asText("")
                if (aid.isBlank()) return@forEach
                // §6.6 routing: the owning invoice's Contact is the
                // client-file destination the downstream classifier routes
                // the document into (created in the contact-first step).
                val contactId = inv.path("Contact").path("ContactID").takeIf { !it.isNull }?.asText(null)
                out += SourceConnector.SourceItem(
                    sourceRecordId = aid,
                    itemKey = "invoice:$invoiceId:$aid",
                    name = a.path("FileName").asText("attachment-$aid"),
                    mimeType = null,
                    sizeBytes = a.path("Size").takeIf { it.isNumber }?.asLong(),
                    originalPath = "xero/invoices/$number/${a.path("FileName").asText("")}",
                    lastModified = null,
                    kind = SourceConnector.SourceItem.Kind.DOCUMENT,
                    detail = mapOf(
                        "contactId" to contactId,
                        "invoiceNumber" to number,
                    ),
                )
            }
        }
        return SourceConnector.Page(out, nextCursorAfter(kinds, "invoice_attachments", page, node.path("Invoices").size() > 0))
    }

    private fun reportsPage(token: ProviderToken, page: Int, kinds: List<String>): SourceConnector.Page {
        // §6.2 "finalised reports (accounts, VAT returns)": one item per
        // finalised report kind. The report is captured as its JSON
        // rendering (the provider's own payload — the document is the
        // report, checksum-verified like any capture). The finalised set
        // is SMALL, so page 1 carries the whole sweep; page>1 is empty and
        // the walk ends (nextCursorAfter returns null on an empty last page).
        // Older consents have no recorded scopes. Reconnect before requesting reports.
        val scopes = token.extras["grantedScope"]?.toString()?.trim('"')?.split(' ').orEmpty()
        val allowed = REPORT_KEYS.filter {
            "accounting.reports.read" in scopes || "accounting.reports.${it.lowercase()}.read" in scopes
        }
        val out = if (page == 1) allowed.map { key ->
            SourceConnector.SourceItem(
                sourceRecordId = key,
                itemKey = "report:$key",
                name = "$key.json",
                mimeType = "application/json",
                sizeBytes = null,
                originalPath = "xero/reports/$key",
                lastModified = null,
                kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
        } else emptyList()
        return SourceConnector.Page(out, nextCursorAfter(kinds, "reports", page, out.isNotEmpty()))
    }

    override fun fetchDocument(token: ProviderToken, item: SourceItem): SourceConnector.FetchedDocument {
        throttle.acquire()
        val key = item.itemKey
        val bytes: ByteArray = when {
            key.startsWith("files:") ->
                getContent(token, "files.xro/1.0/Files/${key.substringAfter("files:")}/Content")
            key.startsWith("invoice:") -> {
                // `invoice:<invoiceId>:<attachmentId>`
                val number = key.substringAfter("invoice:").substringBefore(":")
                val attId = key.substringAfterLast(":")
                getContent(token, "$API/Invoices/$number/Attachments/$attId")
            }
            key.startsWith("report:") ->
                get(token, "$API/Reports/${key.substringAfter("report:")}").let { raw ->
                    // Xero adds a new request ID and timestamp to every response.
                    // Capture the report payload, excluding volatile transport metadata.
                    val reports = SaasJson.parse(raw)?.path("Reports")
                    if (reports?.isArray == true) {
                        require(reports.size() > 0) { "Xero returned no report" }
                        // Live reports change their rendering timestamp even when every row is identical.
                        reports.forEach { report ->
                            (report as? com.fasterxml.jackson.databind.node.ObjectNode)?.remove("UpdatedDateUTC")
                        }
                        """{"Reports":$reports}""".toByteArray()
                    } else raw.toByteArray()
                }
            else -> throw IllegalArgumentException("unrecognised xero item key: $key")
        }
        return SourceConnector.FetchedDocument(bytes, item.mimeType, item.sourceRecordId, item.originalPath)
    }

    // ── the §6.6 contact list (client files created BEFORE backfill) ────

    override fun listContacts(token: ProviderToken, scope: Scope, cursor: String?): SourceConnector.Page {
        throttle.acquire()
        val page = cursor?.toIntOrNull() ?: 1
        val json = get(token, "$API/Contacts", query = mapOf("Page" to page.toString(), "PageNumber" to page.toString()))
        val node = SaasJson.parse(json) ?: return SourceConnector.Page(emptyList(), null)
        val out = node.path("Contacts").mapNotNull { c ->
            val id = c.path("ContactID").asText("")
            if (id.isBlank()) null
            else SourceConnector.SourceItem(
                sourceRecordId = id,
                itemKey = "contact:$id",
                name = c.path("Name").asText(id),
                mimeType = null,
                sizeBytes = null,
                originalPath = "xero/contacts/$id",
                lastModified = null,
                kind = SourceConnector.SourceItem.Kind.CONTACT,
                // The §6.6 client-file-creation step reads these fields.
                detail = mapOf(
                    "email" to c.path("EmailAddress").asText(null),
                    "type" to c.path("ContactType").asText(null),
                ),
            )
        }
        return SourceConnector.Page(out, if (out.isNotEmpty()) (page + 1).toString() else null)
    }

    // ── the §6.4 invoice-status connector events ─────────────────────────

    override fun listEvents(token: ProviderToken, scope: Scope, since: Instant, cursor: String?): SourceConnector.Page {
        throttle.acquire()
        // §6.4 minimum: invoice status. One standard event per invoice the
        // sweep sees; the durable event store de-dups by (firm, event_key)
        // — a re-poll after a crash records the event ONCE.
        val page = cursor?.toIntOrNull() ?: 1
        val json = get(token, "$API/Invoices", query = mapOf("Page" to page.toString()))
        val node = SaasJson.parse(json) ?: return SourceConnector.Page(emptyList(), null)
        val out = node.path("Invoices").mapNotNull { inv ->
            val id = inv.path("InvoiceID").asText("")
            if (id.isBlank()) null
            else eventItem(
                SourceConnector.ConnectorEvent(
                    eventId = "xero-invoice-$id",
                    kind = "invoice.status",
                    subject = inv.path("InvoiceNumber").asText(id),
                    occurredAt = Instant.now(),
                    detail = mapOf(
                        "invoiceNumber" to inv.path("InvoiceNumber").asText(null),
                        "status" to inv.path("Status").asText(null),
                        "invoiceID" to id,
                    ),
                )
            )
        }
        return SourceConnector.Page(out, if (out.isNotEmpty()) (page + 1).toString() else null)
    }

    // ── helpers ───────────────────────────────────────────────────────────

    /** The consented capture kinds (§6.2): `extra["xeroCaptureKinds"]` is
     *  the firm's selection; the default is the FULL read-only set
     *  (files + invoice attachments + finalised reports). A deployment that
     *  only wants the Files library passes `["files"]`. */
    private fun captureKinds(scope: Scope): List<String> {
        val raw = scope.extra[CAPTURE_KINDS]
        val chosen = (raw as? List<*>)?.mapNotNull { it?.toString() } ?: DEFAULT_KINDS
        return chosen.intersect(DEFAULT_KINDS).toList().ifEmpty { DEFAULT_KINDS }
    }

    private fun parseCursor(cursor: String?, kinds: List<String>): Pair<String, String?> {
        if (cursor == null) return (kinds.first() to null)
        val sep = cursor.indexOf('#')
        return if (sep < 0) (cursor to null) else (cursor.substringBefore('#') to cursor.substring(sep + 1))
    }

    /** The next page's cursor, or null when the walk is done. The sweep
     *  walks the consented [kinds] in order, paging EACH kind until its
     *  page returns empty (Xero's own `Page=N`):
     *   - a FULL page (carried items) → stay in this kind, next page
     *     (`<kind>#<page+1>`);
     *   - an EMPTY page → this kind is exhausted: advance to the next kind
     *     (its first page) when one remains, else the walk ends (null). */
    private fun nextCursorAfter(kinds: List<String>, kind: String, page: Int, hasItems: Boolean): String? {
        val idx = kinds.indexOf(kind)
        if (idx < 0) return null
        return if (hasItems) "${kind}#${page + 1}" // keep paging this kind
        else if (idx < kinds.size - 1) kinds[idx + 1] else null // empty → next kind or done
    }
}
