package com.haawks.connector.handoff

import com.haawks.connector.support.ConnectorTestData
import com.haawks.connector.support.ConnectorTestSupport
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

/**
 * The durable capture handoff (§6.6/6.7: "nothing is lost"). One
 * [CaptureHandoff.registerAndEnqueue] is one transaction: a `files` +
 * `file_versions` row, a CAPTURED `document_captures` row, and a
 * `document.captured` outbox row — all three commit or roll back together
 * (the P0-1 consistency rule). Plus the two de-dup / destination probes
 * the worker's per-item path builds on ([firmHasSha256],
 * [clientFileExists]).
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class CaptureHandoffTest {

    @Autowired private lateinit var handoff: CaptureHandoff
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var tx: TransactionTemplate

    private val t = ConnectorTestData.u(ConnectorTestData.TENANT)
    private val f = ConnectorTestData.u(ConnectorTestData.FIRM)
    private val cf = ConnectorTestData.u(ConnectorTestData.CLIENT_FILE)

    @BeforeEach
    fun setUp() {
        ConnectorTestSupport.clean(jdbc)
        ConnectorTestSupport.seedClientFile(jdbc, ConnectorTestData.TENANT, ConnectorTestData.FIRM, ConnectorTestData.CLIENT_FILE)
    }

    @Test
    fun `registerAndEnqueue writes all three rows in one transaction`() {
        val docId = ConnectorTestData.u(ConnectorTestData.DOC)
        val registered = tx.execute {
            handoff.registerAndEnqueue(
                tenantId = t, firmId = f, clientFileId = cf, documentId = docId,
                originalName = "invoice-001.pdf", mimeType = "application/pdf",
                sizeBytes = 42, sha256 = ConnectorTestSupport.sha256Hex("inv-1".toByteArray()),
                storageKey = "11111111-1111-1111-1111-111111111111/22222222-2222-2222-2222-222222222222/$docId-invoice-001.pdf"
            )
        }!!
        assertEquals(docId, registered.documentId)
        assertEquals(1, registered.version)
        assertTrue(registered.eventId != null, "the event id is minted once per capture")

        // All three rows exist and agree.
        val file = jdbc.queryForMap(
            "SELECT sha256, storage_key, storage_backend, version, is_latest FROM tenant_common.files WHERE id = ?",
            docId
        )
        assertEquals("wasabi", file["storage_backend"])
        val capture = jdbc.queryForMap(
            "SELECT status, upload_source FROM tenant_common.document_captures WHERE document_id = ?", docId
        )
        assertEquals("CAPTURED", capture["status"])
        assertEquals(CaptureHandoff.UPLOAD_SOURCE, capture["upload_source"])
        val event = jdbc.queryForMap(
            "SELECT event_type, status, published FROM tenant_common.outbox_events WHERE aggregate_id = ?", docId
        )
        assertEquals("document.captured", event["event_type"])
        assertEquals("PENDING", event["status"])
        assertEquals(false, event["published"], "the dispatcher claims it later; the handoff never publishes")
    }

    @Test
    fun `a failed outbox insert rolls back the whole capture — no orphan document row`() {
        val docId = java.util.UUID.randomUUID()
        // TransactionTemplate.execute rethrows the callback's exception after
        // rolling back (it does NOT swallow to a null return) — so the
        // forced PK clash surfaces as a thrown DataAccessException. The
        // compensation half of the P0-1 rule is that nothing survives it.
        // Expect the base DataIntegrityViolationException: H2 translates a
        // PK clash (SQLState 23505) directly to it, while some drivers go
        // through the DuplicateKeyException subclass — the base type covers
        // both.
        org.junit.jupiter.api.assertThrows<org.springframework.dao.DataIntegrityViolationException> {
            tx.execute {
                val registered = handoff.registerAndEnqueue(
                    tenantId = t, firmId = f, clientFileId = cf, documentId = docId,
                    originalName = "x.pdf", mimeType = null, sizeBytes = 5,
                    sha256 = "000000000000000000000000000000000000000000000000000000000000000000",
                    storageKey = "k/$docId"
                )
                // Insert the SAME outbox id twice, AFTER the three handoff
                // writes: the second hits the PK and throws inside the
                // transaction, forcing a full rollback of everything.
                jdbc.update("INSERT INTO tenant_common.outbox_events (id, tenant_id, aggregate_type, aggregate_id, event_type, payload, status) " +
                    "VALUES ('dup', ?, 'document', 'dup', 'document.captured', '{}', 'PENDING')", t.toString())
                jdbc.update("INSERT INTO tenant_common.outbox_events (id, tenant_id, aggregate_type, aggregate_id, event_type, payload, status) " +
                    "VALUES ('dup', ?, 'document', 'dup', 'document.captured', '{}', 'PENDING')", t.toString()) // PK clash
                registered
            }
        }
        // Nothing survived the rollback:
        assertEquals(0, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.files WHERE id = ?", docId))
        assertEquals(0, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.document_captures WHERE document_id = ?", docId))
        assertEquals(0, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.outbox_events WHERE aggregate_id = ?", docId))
    }

    @Test
    fun `the outbox payload carries the shared DOCUMENT_CAPTURED wire field set`() {
        val docId = ConnectorTestData.u(ConnectorTestData.DOC)
        tx.execute {
            handoff.registerAndEnqueue(t, f, cf, docId, "a.pdf", "application/pdf", 7, "abc", "k")
        }
        val payload = jdbc.queryForObject(
            "SELECT payload FROM tenant_common.outbox_events WHERE aggregate_id = ?", String::class.java, docId
        )!!
        val json = com.fasterxml.jackson.databind.ObjectMapper().readTree(payload)
        assertEquals(docId.toString(), json["documentId"].asText())
        assertEquals(t.toString(), json["tenantId"].asText())
        assertEquals(f.toString(), json["firmId"].asText())
        assertEquals("abc", json["sha256"].asText())
        assertEquals("application/pdf", json["contentType"].asText())
        assertEquals(7, json["fileSize"].asLong())
        assertTrue(json["capturedAt"].isTextual, "capturedAt travels as an ISO string (no JavaTimeModule on the outbox mapper)")
        assertTrue(json["eventId"].isTextual)
    }

    @Test
    fun `firmHasSha256 — the content-hash de-dup probe is firm-scoped`() {
        val sha = ConnectorTestSupport.sha256Hex("already-in-the-firm".toByteArray())
        ConnectorTestSupport.seedFileWithSha256(jdbc, ConnectorTestData.TENANT, ConnectorTestData.FIRM, "90000000-0000-0000-0000-000000000000", sha)
        assertTrue(handoff.firmHasSha256(t, f, sha))
        assertFalse(handoff.firmHasSha256(t, f, sha256OfSomethingElse()))
        // Another firm with the same content: the probe is firm-scoped.
        val otherFirm = ConnectorTestData.u(ConnectorTestData.OTHER_FIRM)
        assertFalse(handoff.firmHasSha256(t, otherFirm, sha))
    }

    @Test
    fun `an unassigned capture (matching-driven, V7) leaves the client file NULL everywhere`() {
        val docId = ConnectorTestData.u(ConnectorTestData.DOC)
        tx.execute {
            handoff.registerAndEnqueue(
                tenantId = t, firmId = f, clientFileId = null, documentId = docId,
                originalName = "drive/invoices/inv-7.pdf", mimeType = "application/pdf",
                sizeBytes = 9, sha256 = "def",
                storageKey = "$t/$f/inbox/$docId-inv-7.pdf"
            )
        }
        // The document row + capture registry carry NO client file — the
        // pipeline's matching decides the client later, not the capture.
        val file = jdbc.queryForMap(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ?", docId)
        assertNull(file["client_file_id"], "an unassigned capture stays in the firm-level inbox lane")
        val capture = jdbc.queryForMap(
            "SELECT client_file_id, status FROM tenant_common.document_captures WHERE document_id = ?", docId)
        assertNull(capture["client_file_id"])
        assertEquals("CAPTURED", capture["status"])
        // The outbox event is still enqueued (the pipeline half is unchanged)
        // and OMITS the clientFileId wire key.
        assertEquals(1, ConnectorTestSupport.count(jdbc,
            "SELECT count(*) FROM tenant_common.outbox_events WHERE aggregate_id = ?", docId))
        val payload = jdbc.queryForObject(
            "SELECT payload FROM tenant_common.outbox_events WHERE aggregate_id = ?", String::class.java, docId)!!
        val json = com.fasterxml.jackson.databind.ObjectMapper().readTree(payload)
        assertFalse(json.has("clientFileId"), "the wire key is omitted for unassigned captures")
        assertEquals(docId.toString(), json["documentId"].asText())
    }

    @Test
    fun `clientFileExists — the destination guard is tenant + firm scoped`() {
        val otherFirm = ConnectorTestData.u(ConnectorTestData.OTHER_FIRM)
        val otherTenant = ConnectorTestData.u(ConnectorTestData.OTHER_TENANT)
        assertTrue(handoff.clientFileExists(t, f, cf), "the seeded file is live for its own tenant+firm")
        assertFalse(handoff.clientFileExists(t, otherFirm, cf), "a different firm cannot see the file")
        assertFalse(handoff.clientFileExists(otherTenant, f, cf), "a different tenant cannot see the file")
    }

    private fun sha256OfSomethingElse() = ConnectorTestSupport.sha256Hex("some-other-content".toByteArray())
}
