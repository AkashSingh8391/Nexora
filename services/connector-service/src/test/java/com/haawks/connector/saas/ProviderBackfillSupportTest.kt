package com.haawks.connector.saas

import com.haawks.connector.registry.ConnectorRegistry
import com.haawks.connector.support.ConnectorTestData
import com.haawks.connector.support.ConnectorTestSupport
import com.haawks.connector.support.FakeCredentialResolver
import com.haawks.connector.support.FakeProviderHttpClient
import com.haawks.connector.support.FakeProviderHttpClient.Script
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate

/**
 * The durable provider backfill support (§6.6 contact-first + §6.4 event
 * landing) against the REAL graph: the test-profile [SaaSSources] bundle
 * (the four providers built on the scripted fakes), the [ConnectorRegistry]
 * that registers them, and the real H2 stores. No provider is ever dialed
 * (the [FakeProviderHttpClient] is the only transport in the test profile).
 */
/** The SaaS base URLs are redirected to the SAME fake hosts the pure-unit
 *  [SaasProviderSourceTest] scripts its [FakeProviderHttpClient] routes on
 *  (the `fakeProps()` values) — the autowired [SaaSSources] bean is built
 *  from the context's [com.haawks.connector.config.ConnectorProperties],
 *  and without these overrides it would script against the real provider
 *  base URLs and 500 every call. */
@SpringBootTest(
    properties = [
        "spring.profiles.active=test",
        "haawks.connector.saas.m365-graph-base=https://graph.example/v1.0",
        "haawks.connector.saas.xero-base=https://xero.example",
        "haawks.connector.saas.google-drive-base=https://drive.example/v3",
        "haawks.connector.saas.dropbox-api-base=https://dbapi.example",
        "haawks.connector.saas.dropbox-content-base=https://dbcontent.example",
    ]
)
class ProviderBackfillSupportTest {

    @Autowired private lateinit var registry: ConnectorRegistry
    @Autowired private lateinit var support: ProviderBackfillSupport
    @Autowired private lateinit var http: FakeProviderHttpClient
    @Autowired private lateinit var resolver: FakeCredentialResolver
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = ConnectorTestData.u(ConnectorTestData.TENANT)
    private val firm = ConnectorTestData.u(ConnectorTestData.FIRM)

    @BeforeEach
    fun setUp() {
        ConnectorTestSupport.clean(jdbc)
        http.reset()
        resolver.reset()
    }

    @AfterEach
    fun tearDown() {
        resolver.reset()
    }

    // ── registry: the four §6 providers are registered in the test profile ──

    @Test
    fun `the registry serves all four saas providers in the test profile`() {
        val supported = registry.supported()
        assertTrue("microsoft365" in supported && "xero" in supported && "googledrive" in supported && "dropbox" in supported,
            "the four §6 providers register by source type: $supported")
        assertTrue(registry.get("xero") is com.haawks.connector.saas.xero.XeroSource)
        assertTrue(registry.get("dropbox") is com.haawks.connector.saas.dropbox.DropboxSource)
        assertThrows<ConnectorRegistry.UnknownSourceException> { registry.get("no-such-source") }
    }

    // ── §6.6 contact-first: client files are created BEFORE document backfill ──

    @Test
    fun `xero contact-first provision creates party+file, and a re-run only matches`() {
        // The autowired fake http + resolver are SHARED singletons across
        // the context — reset them, then script this test's own routes
        // immediately before the call so no other test's queue can leak.
        http.reset(); resolver.reset()
        resolver.set(ConnectorTestData.FIRM, "xero", XERO_CRED)
        http.route("GET https://xero.example/api.xro/2.0/Contacts",
            Script(200, """{"Contacts":[{"ContactID":"c1","Name":"Acme Ltd","EmailAddress":"a@acme.com","ContactType":"COMPANY"}]}"""),
            Script(200, """{"Contacts":[]}"""),
        )

        val created = support.provisionClientFiles(tenant, firm, "xero")
        assertEquals(1, created, "the first run creates the client party + file for the contact")
        assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.client_parties WHERE firm_id = ?", firm))
        assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.client_files WHERE firm_id = ?", firm))
        assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.connector_client_file_links WHERE firm_id = ?", firm))

        // A RE-RUN (a crashed backfill re-driven, §6.6) must NOT duplicate:
        // the de-dup link row already exists, so the contact is matched, not
        // re-created. No new party/file rows — the counts stay at one. The
        // re-walk re-dials the provider, so the route is re-scripted to the
        // same contact list (the provider returns the same data on a re-read).
        http.route("GET https://xero.example/api.xro/2.0/Contacts",
            Script(200, """{"Contacts":[{"ContactID":"c1","Name":"Acme Ltd","EmailAddress":"a@acme.com","ContactType":"COMPANY"}]}"""),
            Script(200, """{"Contacts":[]}"""),
        )
        val rerun = support.provisionClientFiles(tenant, firm, "xero")
        assertEquals(0, rerun)
        assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.client_parties WHERE firm_id = ?", firm),
            "a re-provision never creates a duplicate client")
    }

    @Test
    fun `a file-only source is a clean no-op for the contact-first step`() {
        // Google Drive exposes no contact list — the §6.6 step is a clean
        // zero, not an error (only Xero §6.2 carries the contact list).
        resolver.set(ConnectorTestData.FIRM, "googledrive", GDRIVE_CRED)
        assertEquals(0, support.provisionClientFiles(tenant, firm, "googledrive"))
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.client_parties WHERE firm_id = ?", firm))
    }

    // ── §6.4 connector events: the standard schema de-dups on re-poll ──────

    @Test
    fun `xero invoice-status events record once, a re-poll records zero`() {
        resolver.set(ConnectorTestData.FIRM, "xero", XERO_CRED)
        http.route("GET https://xero.example/api.xro/2.0/Invoices",
            Script(200, """{"Invoices":[{"InvoiceID":"i1","InvoiceNumber":"INV-9","Status":"DUE"}]}"""),
            Script(200, """{"Invoices":[]}"""),
        )

        val first = support.recordEvents(tenant, firm, "xero", java.time.Instant.now())
        assertEquals(1, first, "the first poll records the invoice status")
        val row = jdbc.queryForMap(
            "SELECT kind, subject, event_key FROM tenant_common.connector_provider_events WHERE firm_id = ?", firm
        )
        assertEquals("invoice.status", row["kind"].toString())
        assertEquals("INV-9", row["subject"].toString())
        assertEquals("xero:xero-invoice-i1", row["event_key"].toString(), "the (firm, event_key) de-dup key")

        // A re-poll that re-sees the same invoice records NOTHING new
        // (the "be de-duplicated" posture applied to events). The provider
        // re-read is re-scripted to the same invoice list (a provider returns
        // the same data on a re-read; only the store's de-dup is new).
        http.route("GET https://xero.example/api.xro/2.0/Invoices",
            Script(200, """{"Invoices":[{"InvoiceID":"i1","InvoiceNumber":"INV-9","Status":"DUE"}]}"""),
            Script(200, """{"Invoices":[]}"""),
        )
        val repoll = support.recordEvents(tenant, firm, "xero", java.time.Instant.now())
        assertEquals(0, repoll)
        assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.connector_provider_events WHERE firm_id = ?", firm))
    }

    @Test
    fun `polling a file-only source records no events, not an error`() {
        // Drive has no event stream: pollEvents returns an empty page, the
        // store records zero — a clean no-op.
        resolver.set(ConnectorTestData.FIRM, "googledrive", GDRIVE_CRED)
        assertEquals(0, support.recordEvents(tenant, firm, "googledrive", java.time.Instant.now()))
    }
}
