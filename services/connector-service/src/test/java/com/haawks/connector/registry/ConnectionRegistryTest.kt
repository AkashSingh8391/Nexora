package com.haawks.connector.registry

import com.haawks.connector.cred.CredentialEnvelope
import com.haawks.connector.store.ConnectionStore
import com.haawks.connector.store.ConnectResult
import com.haawks.connector.support.ConnectorTestData
import com.haawks.connector.support.ConnectorTestSupport
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.io.File

/**
 * The connection registry (§6.6 "Connector authentication/consent" +
 * "Connection status"). Two halves:
 *
 *  - [ConnectorService] (the autowired bean; no sealing key in the test
 *    env) — connect / disconnect / status / probe, each sealed into the
 *    shared tamper-evident audit chain. The `local_folder` provider's
 *    consent check is "the consented root is a readable dir under the
 *    source base", so the test creates that base dir on disk first.
 *
 *  - [ConnectionStore] built with a REAL sealing key — the credential
 *    envelope round-trips through the `credential_envelope` column
 *    (seal at rest, decrypt at the single door), and a no-key store
 *    refuses to persist a plaintext token.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class ConnectionRegistryTest {

    @Autowired private lateinit var service: ConnectorService
    @Autowired private lateinit var store: ConnectionStore
    @Autowired private lateinit var namedJdbc: NamedParameterJdbcTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val firm = ConnectorTestData.u(ConnectorTestData.FIRM)
    private val user = ConnectorTestData.USER

    private fun withFirm(block: () -> Unit) {
        TenantContext.set(ConnectorTestData.TENANT, ConnectorTestData.FIRM)
        try { block() } finally { TenantContext.clear() }
    }

    @BeforeEach
    fun setUp() {
        ConnectorTestSupport.clean(jdbc)
        // Recreate the consent tree per test (class-order independent —
        // see ConnectorTestData.prepareSourceBase): each class's tearDown
        // removes the tree, so the next class's setUp must rebuild it.
        val base = ConnectorTestData.prepareSourceBase()
        File("${base.absolutePath}/invoices").mkdirs()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        ConnectorTestData.deleteSourceBase()
    }

    // ── service-level: connect / status / disconnect + audit chain ─────

    @Test
    fun `connect a local folder records the consent and seals the audit chain`() {
        withFirm {
            val result = service.connect(
                sourceType = "local_folder",
                sourceName = "Client Drive",
                scope = mapOf("root" to "invoices"),
                credential = null,
                actorUserId = user,
            ) as ConnectResult.Connected
            assertFalse(result.reconnected)

            val row = store.get(firm, "local_folder")!!
            assertEquals(ConnectionStore.STATUS_CONNECTED, row.status)
            assertEquals("Client Drive", row.sourceName)
            assertEquals("invoices", row.scope["root"], "the scope envelope round-trips")

            // The connect op sealed into the shared chain under the acting tenant.
            assertEquals(1, ConnectorTestSupport.verifyAuditChain(jdbc, ConnectorTestData.TENANT))
        }
    }

    @Test
    fun `a second connect of the same source is an idempotent upsert, not a duplicate`() {
        withFirm {
            service.connect("local_folder", "Drive A", emptyMap(), null, user)
            val second = service.connect("local_folder", "Drive B", mapOf("root" to "invoices"), null, user) as ConnectResult.Connected
            assertTrue(second.reconnected, "the upsert reports a reconnect")
            assertEquals("Drive B", store.get(firm, "local_folder")!!.sourceName, "the same row is updated")
            assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM public.connector_connections WHERE firm_id = ?", firm))
        }
    }

    @Test
    fun `disconnect wipes the credential and the status view reflects it`() {
        withFirm {
            service.connect("local_folder", "Drive", emptyMap(), null, user)
            assertTrue(service.disconnect("local_folder", user))
            assertEquals(ConnectionStore.STATUS_DISCONNECTED, store.get(firm, "local_folder")!!.status)
            val status = service.status(user)
            assertEquals(1, status.size)
            assertEquals(ConnectionStore.STATUS_DISCONNECTED, status[0]["status"])
        }
    }

    @Test
    fun `a connect whose consent root is gone is registered on ERROR status, not CONNECTED`() {
        withFirm {
            // Remove the consented sub-root: the probe is a retryable Failure,
            // so the consent is still registered but lands on status ERROR.
            File("${ConnectorTestData.SOURCE_BASE}/invoices").deleteRecursively()
            val result = service.connect("local_folder", "Nope", mapOf("root" to "invoices"), null, user)
            assertTrue(result is ConnectResult.Connected, "a retryable probe failure still registers the consent")
            assertEquals(ConnectionStore.STATUS_ERROR, store.get(firm, "local_folder")!!.status)
        }
    }

    @Test
    fun `an unknown source type is refused, not persisted`() {
        withFirm {
            assertThrowsService("goobook")
        }
    }

    private fun assertThrowsService(sourceType: String) {
        withFirm {
            org.junit.jupiter.api.assertThrows<ConnectorRegistry.UnknownSourceException> {
                service.connect(sourceType, "X", emptyMap(), null, user)
            }
            assertNull(store.get(firm, sourceType), "an unknown source leaves no connection row")
        }
    }

    // ── store-level: the credential envelope at rest ─────────────────────

    @Test
    fun `a credential seals at rest and only its single door returns the plaintext`() {
        val key = CredentialEnvelope.keyFrom(java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 5 }))!!
        val sealedStore = ConnectionStore(namedJdbc, key)
        assertTrue(sealedStore.connect(firm, "local_folder", "Bank", emptyMap(), "super-secret-token", user) is ConnectResult.Connected)

        // The column holds ciphertext that does NOT contain the plaintext token.
        val envelope = jdbc.queryForObject(
            "SELECT credential_envelope FROM public.connector_connections WHERE firm_id = ? AND source_type = ?",
            String::class.java, firm, "local_folder",
        )!!
        assertFalse(envelope.contains("super-secret-token"), "the DB never stores the plaintext token")

        // The single decrypt door round-trips it.
        val resolved = sealedStore.credentialFor(firm, "local_folder")
        assertTrue(resolved.hasCredential)
        assertEquals("super-secret-token", resolved.plaintext)

        // Disconnect destroys the credential; the door then reports none.
        sealedStore.disconnect(firm, "local_folder", user)
        assertNull(sealedStore.credentialFor(firm, "local_folder").plaintext, "a wiped credential is a clean 'none'")
    }

    @Test
    fun `a store with no sealing key refuses to persist a plaintext credential`() {
        val unkeyed = ConnectionStore(namedJdbc, credentialKey = null)
        val result = unkeyed.connect(firm, "local_folder", "Bank", emptyMap(), "plain-token", user)
        val rejected = result as ConnectResult.Rejected
        assertTrue(rejected.reason.contains("sealing", ignoreCase = true))
        assertNull(unkeyed.get(firm, "local_folder"), "no plaintext token is written when sealing is unavailable")
    }
}
