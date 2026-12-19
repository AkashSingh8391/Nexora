package com.nexora.connector.saas

import com.nexora.connector.saas.dropbox.DropboxSource
import com.nexora.connector.saas.gdrive.GoogleDriveSource
import com.nexora.connector.saas.microsoft365.Microsoft365Source
import com.nexora.connector.saas.xero.XeroSource
import com.nexora.connector.spi.SourceConnector
import com.nexora.connector.support.FakeCredentialResolver
import com.nexora.connector.support.FakeProviderHttpClient
import com.nexora.connector.support.FakeProviderHttpClient.Script
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows

/**
 * The four §6 SaaS provider adapters, exercised against the SCRIPTED
 * [FakeProviderHttpClient] + [fakeResolver] credential seams — no Spring
 * context, no real provider is ever dialed. Each test asserts BOTH halves
 * of the seam:
 *  - the request shape the provider sent (the URL path + the Bearer /
 *    tenant header + the query or JSON body, read back from
 *    [FakeProviderHttpClient.recorded]);
 *  - the SPI result the adapter decoded from the scripted response.
 *
 * Covered: the §6.5 token-expiry detection, the Xero §6.2 document sweep
 * (Files → invoice attachments → reports, the queued/throttled walk), the
 * §6.6 Xero contact list (the client-file-creation walk), the §6.4 Xero
 * invoice-status event poll, and the [XeroThrottle] bounded-wait posture
 * ("proceeds past the cap" rather than blocking or failing).
 */
class SaasProviderSourceTest {

    private lateinit var http: FakeProviderHttpClient
    private val xeroScope = SourceConnector.Scope()

    @BeforeEach
    fun setUp() {
        http = FakeProviderHttpClient()
    }

    /** A paged walk to completion (the SPI's cursor contract). */
    private fun walkItems(connector: SourceConnector, scope: SourceConnector.Scope): List<SourceConnector.SourceItem> {
        val out = mutableListOf<SourceConnector.SourceItem>()
        var cursor: String? = null
        do {
            val page = connector.list(scope, cursor)
            out += page.items
            cursor = page.nextCursor
        } while (cursor != null)
        return out
    }

    // ── XERO ─────────────────────────────────────────────────────────────

    @Test
    fun `xero probe authenticates against the org descriptor with the tenant header`() {
        http.route("GET https://xero.example/api.xro/2.0/Organisation",
            Script(200, """{"Organisations":[{"Name":"Acme Books"}]}"""))
        val src = XeroSource(http, FakeCredentialResolver(), fakeProps(), XeroThrottle.fromProps(fakeProps()))

        val ok = src.authenticate(xeroScope, SourceConnector.Envelope(XERO_CRED)) as SourceConnector.AuthResult.Ok
        assertEquals("Acme Books", ok.sourceDisplayName)

        // The request carried the Bearer token + the per-org tenant header.
        val call = http.callFor("/Organisation")
        assertNotNull(call)
        assertEquals("Bearer tok-xero", call!!.headers["Authorization"])
        assertEquals("ORG-42", call.headers["xero-tenant-id"])
        assertEquals("application/json", call.headers["Accept"])
    }

    @Test
    fun `xero document sweep walks only the consented files kind`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))

        // Only the Files kind is consented (the walk stays on that one).
        val filesOnly = SourceConnector.Scope(extra = mapOf(XeroSource.CAPTURE_KINDS to listOf("files")))
        http.route("GET https://xero.example/files.xro/1.0/Files",
            Script(200, """{"Items":[{"Id":"f1","Name":"a.txt","MimeType":"text/plain","Size":10}]}"""),
            Script(200, """{"Items":[]}"""),
        )

        withActingFirm {
            val items = walkItems(src, filesOnly)
            assertEquals(listOf("a.txt"), items.map { it.name })
            assertEquals("files:f1", items.single().itemKey)
            assertEquals(SourceConnector.SourceItem.Kind.DOCUMENT, items.single().kind)
            // A files-only consent must NOT sweep attachments or reports.
            assertNull(http.callFor("Attachments"), "files-only consent must not sweep attachments")
            assertNull(http.callFor("/Reports/"), "files-only consent must not sweep reports")
            val q = http.callFor("/Files")!!.query["page"]
            assertEquals("1", q)
        }
    }

    @Test
    fun `xero fetch resolves each item-key namespace to its content endpoint`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))
        http.route("GET https://xero.example/files.xro/1.0/Files/",
            Script(200, "file-bytes", "application/octet-stream"))
        http.route("GET https://xero.example/api.xro/2.0/Invoices/",
            Script(200, "att-bytes", "application/pdf"))
        http.route("GET https://xero.example/api.xro/2.0/Reports/",
            Script(200, """{"Report":"BalanceSheet"}""", "application/json"))

        withActingFirm {
            val fileItem = SourceConnector.SourceItem(
                sourceRecordId = "f1", itemKey = "files:f1", name = "a.txt",
                mimeType = null, sizeBytes = null, originalPath = "xero/files/a.txt",
                lastModified = null, kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
            assertEquals("file-bytes", src.fetch(fileItem).bytes.toString(Charsets.UTF_8))
            assertEquals("Files/f1/Content", http.callFor("/Files/")!!.url.substringAfter("https://xero.example/files.xro/1.0/"))

            val attItem = SourceConnector.SourceItem(
                sourceRecordId = "a1", itemKey = "invoice:INV-1:a1", name = "att.pdf",
                mimeType = null, sizeBytes = null, originalPath = "xero/invoices/INV-1/att.pdf",
                lastModified = null, kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
            assertEquals("att-bytes", src.fetch(attItem).bytes.toString(Charsets.UTF_8))
            // The attachment fetch re-resolves BOTH the invoice + the attachment id.
            assertEquals("Invoices/INV-1/Attachments/a1", http.callFor("/Attachments/")!!.url.substringAfter("https://xero.example/api.xro/2.0/"))

            val reportItem = SourceConnector.SourceItem(
                sourceRecordId = "BalanceSheet", itemKey = "report:BalanceSheet", name = "balancesheet",
                mimeType = "application/json", sizeBytes = null, originalPath = "xero/reports/BalanceSheet",
                lastModified = null, kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
            assertEquals("""{"Report":"BalanceSheet"}""", src.fetch(reportItem).bytes.toString(Charsets.UTF_8))
            assertEquals("Reports/BalanceSheet", http.callFor("/Reports/")!!.url.substringAfter("https://xero.example/api.xro/2.0/"))
        }
    }

    @Test
    fun `xero contact list is the client-file-creation walk`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))
        http.route("GET https://xero.example/api.xro/2.0/Contacts",
            Script(200, """{"Contacts":[{"ContactID":"c1","Name":"Acme Ltd","EmailAddress":"a@acme.com","ContactType":"COMPANY"}]}"""),
            Script(200, """{"Contacts":[]}"""),
        )

        withActingFirm {
            val page1 = src.fetchContacts(xeroScope, null)
            assertEquals(1, page1.items.size)
            val contact = page1.items.single()
            assertEquals(SourceConnector.SourceItem.Kind.CONTACT, contact.kind)
            assertEquals("Acme Ltd", contact.name)
            assertEquals("a@acme.com", contact.detail["email"])
            assertEquals("COMPANY", contact.detail["type"])
            assertEquals("2", page1.nextCursor, "a non-empty page advances to the next")

            val page2 = src.fetchContacts(xeroScope, "2")
            assertEquals(0, page2.items.size)
            assertNull(page2.nextCursor)
        }
    }

    @Test
    fun `xero scans past invoices without attachments and uses invoice IDs`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))
        val scope = SourceConnector.Scope(extra = mapOf(XeroSource.CAPTURE_KINDS to listOf("invoice_attachments")))
        val api = "GET https://xero.example/api.xro/2.0/Invoices"
        http.route(api, Script(200, """{"Invoices":[{"HasAttachments":false}]}"""),
            Script(200, """{"Invoices":[{"InvoiceID":"i2","InvoiceNumber":"A/B","HasAttachments":true}]}"""))
        http.route("$api/i2/Attachments", Script(200, """{"Attachments":[{"AttachmentID":"a2"}]}"""))
        withActingFirm {
            val next = src.list(scope, null).nextCursor
            assertNotNull(next)
            assertEquals("AUTHORISED,PAID", http.recorded.first().query["Statuses"])
            assertEquals("invoice:i2:a2", src.list(scope, next).items.single().itemKey)
        }
    }

    @Test
    fun `xero invoice-status poll emits the standard event items`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))
        http.route("GET https://xero.example/api.xro/2.0/Invoices",
            Script(200, """{"Invoices":[{"InvoiceID":"i1","InvoiceNumber":"INV-9","Status":"DUE"}]}"""),
            Script(200, """{"Invoices":[]}"""),
        )

        withActingFirm {
            val page1 = src.pollEvents(xeroScope, java.time.Instant.now(), null)
            val ev = page1.items.single()
            assertEquals(SourceConnector.SourceItem.Kind.EVENT, ev.kind)
            assertEquals("xero-invoice-i1", ev.sourceRecordId)
            assertEquals("invoice.status", ev.detail["kind"], "the standard kind round-trips in the detail")
            assertEquals("DUE", ev.detail["status"])
            assertEquals("INV-9", ev.name)
            assertEquals("2", page1.nextCursor)
        }
    }

    @Test
    fun `an expired xero credential is a terminal failure, not a silent success`() {
        val resolver = FakeCredentialResolver()
        resolver.set(com.nexora.connector.support.ConnectorTestData.FIRM, "xero", EXPIRED_CRED)
        val src = XeroSource(http, resolver, fakeProps(), XeroThrottle.fromProps(fakeProps()))

        withActingFirm {
            // The list walk reports an EMPTY page (the run is left
            // source-unavailable; the drain will not re-drive it to success).
            val empty = src.list(xeroScope, null)
            assertEquals(0, empty.items.size)
            assertNull(empty.nextCursor)
            // No provider call was ever made — the expiry was caught before
            // the HTTP seam (no wasted 401, no fabricated success).
            assertEquals(0, http.recorded.size, "an expired token must not reach the provider")
        }
    }

    // ── MICROSOFT 365 ────────────────────────────────────────────────────

    @Test
    fun `m365 walk follows Graph nextLink and skips folders`() {
        val src = Microsoft365Source(http, fakeResolver("microsoft365", M365_CRED), fakeProps())

        val page1 = """
            {"value":[
              {"id":"d1","name":"a.pdf","size":10,"driveId":"u1","lastModifiedDateTime":"2020-01-01T00:00:00Z"},
              {"id":"f1","folder":{"childCount":1}}
            ],"@odata.nextLink":"https://graph.example/v1.0/me/drive/root/children?%24skiptoken=2"}
        """.trimIndent()
        val page2 = """{"value":[{"id":"d2","name":"b.pdf","size":5,"driveId":"u1"}]}""".trimIndent()

        http.route("GET https://graph.example/v1.0/me/drive/root/children",
            Script(200, page1),
            Script(200, page2),
        )

        withActingFirm {
            val items = walkItems(src, SourceConnector.Scope())
            assertEquals(listOf("a.pdf", "b.pdf"), items.map { it.name })
            // The folder was dropped; the nextLink (a FULL url) was re-fetched.
            assertNotNull(http.callFor("skiptoken"), "the Graph nextLink was followed")
            // §6.1 provenance: the drive owner + name is the classification hint.
            assertEquals("m365/u1/a.pdf", items.single { it.name == "a.pdf" }.originalPath)
            assertEquals(java.time.Instant.parse("2020-01-01T00:00:00Z"), items.single { it.name == "a.pdf" }.lastModified)
            assertNull(items.single { it.name == "b.pdf" }.lastModified)
        }
    }

    @Test
    fun `m365 fetch re-resolves the drive owner from the provenance path`() {
        val src = Microsoft365Source(http, fakeResolver("microsoft365", M365_CRED), fakeProps())
        http.route("GET https://graph.example/v1.0/drives/",
            Script(200, "doc-bytes", "application/octet-stream"))

        withActingFirm {
            val item = SourceConnector.SourceItem(
                sourceRecordId = "d1", itemKey = "d1", name = "a.pdf",
                mimeType = "application/pdf", sizeBytes = 10,
                originalPath = "m365/u1/a.pdf", lastModified = null,
                kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
            assertEquals("doc-bytes", src.fetch(item).bytes.toString(Charsets.UTF_8))
            // The drive owner (u1) came from the item's provenance, not the token.
            assertEquals("drives/u1/items/d1/content", http.callFor("/drives/")!!.url.substringAfter("https://graph.example/v1.0/"))
        }
    }

    // ── GOOGLE DRIVE ─────────────────────────────────────────────────────

    @Test
    fun `gdrive probe requests only the supported display name field`() {
        val src = GoogleDriveSource(http, fakeResolver("googledrive", GDRIVE_CRED), fakeProps())
        http.route("GET https://drive.example/v3/about", Script(200, """{"user":{"displayName":"Demo"}}"""))
        val result = src.authenticate(SourceConnector.Scope(root = "root"), SourceConnector.Envelope(GDRIVE_CRED))
        assertTrue(result is SourceConnector.AuthResult.Ok)
        assertEquals("user(displayName)", http.callFor("/about")!!.query["fields"])
    }

    @Test
    fun `gdrive walk bounds by consented root and skips folders`() {
        val src = GoogleDriveSource(http, fakeResolver("googledrive", GDRIVE_CRED), fakeProps())
        http.route("GET https://drive.example/v3/files",
            Script(200, """
                {"files":[
                  {"id":"g1","name":"c.pdf","mimeType":"application/pdf","modifiedTime":"2020-01-01T00:00:00.000Z"},
                  {"id":"g2","name":"sub","mimeType":"application/vnd.google-apps.folder"}
                ]}
            """.trimIndent()),
            Script(200, """{"nextPageToken":"next","files":[]}"""),
            Script(200, """{"files":[{"id":"nested","name":"tax.pdf","size":"42","sha256Checksum":"abc"}]}""")
        )

        val root = SourceConnector.Scope(root = "MYROOT")
        withActingFirm {
            val items = src.list(root, null).items
            assertEquals(listOf("c.pdf", "tax.pdf"), items.map { it.name }, "the folder entry is not a document")
            // The consented root is the `in parents` bound + the provenance hint.
            val q = http.callFor("/files")!!.query["q"] ?: "no q bound sent"
            assertTrue("'MYROOT' in parents" in q)
            assertTrue("trashed=false" in q, "a walk never sweeps the trash")
            assertEquals("drive/MYROOT/c.pdf", items.first().originalPath)
            assertEquals("drive/MYROOT/sub [g2]/tax.pdf", items.last().originalPath)
            assertEquals(42L, items.last().sizeBytes)
            assertEquals("abc", items.last().detail["sha256"])
        }
    }

    @Test
    fun `gdrive fetch downloads the file via alt=media`() {
        val src = GoogleDriveSource(http, fakeResolver("googledrive", GDRIVE_CRED), fakeProps())
        http.route("GET https://drive.example/v3/files/g1",
            Script(200, "gdrive-bytes", "application/pdf"))

        withActingFirm {
            val item = SourceConnector.SourceItem(
                sourceRecordId = "g1", itemKey = "g1", name = "c.pdf",
                mimeType = "application/pdf", sizeBytes = null,
                originalPath = "drive/MYROOT/c.pdf", lastModified = null,
                kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
            assertEquals("gdrive-bytes", src.fetch(item).bytes.toString(Charsets.UTF_8))
            assertEquals("media", http.callFor("/files/g1")!!.query["alt"])
        }
    }

    // ── DROPBOX ───────────────────────────────────────────────────────────

    @Test
    fun `dropbox walk lists files on the api host and skips folders`() {
        val src = DropboxSource(http, fakeResolver("dropbox", DROPBOX_CRED), fakeProps())
        http.route("POST https://dbapi.example/2/files/list_folder",
            Script(200, """
                {"entries":[
                  {".tag":"file","path_lower":"/f/a.pdf","name":"a.pdf","size":10,"server_modified":"2020-01-01T00:00:00Z"},
                  {".tag":"folder","path_lower":"/f/sub","name":"sub"}
                ],"cursor":"tok1","has_more":true}
            """.trimIndent())
        )

        val root = SourceConnector.Scope(root = "/f")
        withActingFirm {
            val page = src.list(root, null)
            assertEquals(listOf("a.pdf"), page.items.map { it.name })
            assertEquals("tok1", page.nextCursor)
            // The request body named the consented root.
            assertEquals("""{"path":"/f","recursive":true}""", http.callFor("/list_folder")!!.bodyText())
        }
    }

    @Test
    fun `dropbox fetch downloads from the content host, distinct from the api host`() {
        val src = DropboxSource(http, fakeResolver("dropbox", DROPBOX_CRED), fakeProps())
        http.route("POST https://dbcontent.example/2/files/download",
            Script(200, "db-bytes", "application/octet-stream"))

        withActingFirm {
            val item = SourceConnector.SourceItem(
                sourceRecordId = "/f/a.pdf", itemKey = "/f/a.pdf", name = "a.pdf",
                mimeType = null, sizeBytes = 10, originalPath = "dropbox:/f/a.pdf",
                lastModified = null, kind = SourceConnector.SourceItem.Kind.DOCUMENT,
            )
            assertEquals("db-bytes", src.fetch(item).bytes.toString(Charsets.UTF_8))
            assertEquals("""{"path":"/f/a.pdf"}""", http.callFor("/download")?.headers?.get("Dropbox-API-Arg"))
            assertEquals("https://dbcontent.example/2/files/download", http.callFor("/download")?.url)
        }
    }

    // ── XERO THROTTLE (§6.2 "queued, throttled work") ───────────────────

    @Test
    fun `the xero throttle waits then proceeds past the cap, never blocks or fails`() {
        val t = XeroThrottle(perMinute = 1, perSecond = 50, maxWaitMs = 200)
        t.acquire() // consume the only per-minute slot
        val start = System.currentTimeMillis()
        t.acquire() // window is full → bounded wait, then proceeds
        val elapsed = System.currentTimeMillis() - start
        // Bounded by maxWaitMs (a little slack for scheduling) — NOT unbounded.
        assertTrue(elapsed < 5_000L, "acquire waited ${elapsed}ms — must be bounded by the cap, not block forever")
    }

    @Test
    fun `a 429 from the provider maps to a retryable fault (the drain re-drives)`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))
        http.route("GET https://xero.example/files.xro/1.0/Files",
            Script(429, """{"error":"rate limited"}"""))

        withActingFirm {
            val ex = assertThrows<ProviderHttpException> {
                src.list(SourceConnector.Scope(extra = mapOf(XeroSource.CAPTURE_KINDS to listOf("files"))), null)
            }
            assertTrue(ex.retryable, "a 429 is a transient fault the drain re-drives, §6.6 nothing-fails-silently")
        }
    }

    @Test
    fun `the SPI is read-only by construction`() {
        val methods = SourceConnector::class.java.methods.map { it.name }
        assertTrue(
            listOf("create", "write", "delete", "update", "send", "draft", "post").none { it in methods },
            "the SPI must expose no write method; the surface is: $methods"
        )
    }
    @Test
    fun `repeated Xero reports ignore rendering time but retain changed rows`() {
        val src = XeroSource(http, fakeResolver("xero", XERO_CRED), fakeProps(), XeroThrottle.fromProps(fakeProps()))
        fun reply(time: Int, amount: Int) = Script(200, """{"Reports":[{"UpdatedDateUTC":$time,"Rows":[$amount]}]}""")
        http.route("GET https://xero.example/api.xro/2.0/Reports/BalanceSheet",
            reply(1, 99), reply(2, 99), reply(3, 101))
        val item = SourceConnector.SourceItem(
            sourceRecordId = "BalanceSheet", itemKey = "report:BalanceSheet", name = "BalanceSheet.json",
            mimeType = "application/json", sizeBytes = null, originalPath = "xero/reports/BalanceSheet",
            lastModified = null, kind = SourceConnector.SourceItem.Kind.DOCUMENT)
        withActingFirm {
            val first = src.fetch(item).bytes
            assertTrue(first.contentEquals(src.fetch(item).bytes))
            assertTrue(!first.contentEquals(src.fetch(item).bytes))
        }
    }
}
