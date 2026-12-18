package com.haawks.connector.bulk

import com.haawks.connector.support.ConnectorTestData
import com.haawks.connector.support.ConnectorTestSupport
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The F5 durable per-item work queue — [BulkImportStore] — exercised
 * against the real H2 mirror (the same portable SQL the Postgres path
 * uses, no RETURNING / PL-pgSQL). The reconciliation counters, the
 * crash-recovery stale-claim, the bounded re-drive, and the per-tenant
 * WHERE-scoping are the D-017 half of §6.6 "nothing is lost."
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class BulkImportStoreTest {

    @Autowired private lateinit var store: BulkImportStore
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val t = ConnectorTestData.u(ConnectorTestData.TENANT)
    private val f = ConnectorTestData.u(ConnectorTestData.FIRM)
    private val clientFile = ConnectorTestData.u(ConnectorTestData.CLIENT_FILE)
    private val cap = 3
    private val stale = Duration.ofSeconds(60)

    private fun q(itemKey: String): BulkImportStore.QueuedItem =
        BulkImportStore.QueuedItem(itemKey = itemKey, fileName = itemKey.substringAfterLast('/'), mimeType = null, sizeBytes = null, sha256 = null)

    private fun newRun(name: String, items: List<BulkImportStore.QueuedItem>): BulkImportStore.Run =
        store.createRun(t, f, name, "BULK", clientFile, "/tmp/$name.zip", items)

    @BeforeEach
    fun setUp() {
        ConnectorTestSupport.clean(jdbc)
    }

    @Test
    fun `create run enqueues every item and stamps the total`() {
        val run = newRun("a", listOf(q("a.txt"), q("b.txt"), q("c.txt")))
        assertEquals(BulkImportStore.RUN_QUEUED, run.status)
        assertEquals(3, run.total)
        assertEquals(3, run.pending, "no item is terminal yet → every one is pending")
        val items = store.items(t, run.id, null, 100)
        assertEquals(3, items.size)
        assertTrue(items.all { it.status == BulkImportStore.ITEM_QUEUED && it.attempts == 0 })
        assertTrue(items.all { it.claimedAt == null })
    }

    @Test
    fun `a fresh claim stamps items and bumps attempts, and a second claim claims only what is unclaimed`() {
        val run = newRun("b", listOf(q("x.txt"), q("y.txt"), q("z.txt")))
        val first = store.claimStaleItems(t, run.id, 10, stale, cap, includeRetryable = false)
        assertEquals(3, first.size)
        assertTrue(first.all { it.attempts == 1 && it.claimedAt != null }, "a fresh claim stamps claimed_at")

        // The just-claimed items are NOT stale within the window → only
        // unclaimed items (none here) are claimable on an immediate re-claim.
        val second = store.claimStaleItems(t, run.id, 10, stale, cap, includeRetryable = false)
        assertTrue(second.isEmpty(), "an immediately-re-claimed fresh claim claims nothing")
    }

    @Test
    fun `a stale claim left by a dead worker is re-claimed on recovery`() {
        val run = newRun("c", listOf(q("only.txt")))
        store.claimStaleItems(t, run.id, 10, stale, cap, includeRetryable = false) // attempts → 1
        val itemId = store.items(t, run.id, null, 1)[0].id

        // Simulate the worker dying mid-item: the row is still QUEUED but
        // its claim stamp is 2 hours old — well past the stale window.
        jdbc.update(
            "UPDATE tenant_common.bulk_import_items SET claimed_at = ? WHERE id = ?",
            Timestamp.from(Instant.now().minus(Duration.ofHours(2))), itemId
        )
        val re = store.claimStaleItems(t, run.id, 10, stale, cap, includeRetryable = false)
        assertEquals(1, re.size)
        assertEquals(2, re[0].attempts, "the re-claim bumps the attempt cap")
    }

    @Test
    fun `finish item bumps the matching counter and sets the document id on capture`() {
        val run = newRun("d", listOf(q("p.txt"), q("q.txt")))
        val items = store.claimStaleItems(t, run.id, 10, stale, cap)
        val docId = UUID.randomUUID()
        store.finishItem(t, run.id, items[0].id, BulkImportStore.ITEM_CAPTURED, docId, null)
        val after = store.run(t, run.id)
        assertEquals(1, after.captured)
        assertEquals(0, after.skipped)
        assertEquals(0, after.failed)
        assertEquals(docId, store.itemById(t, items[0].id).documentId)
        assertEquals(run.total - after.captured - after.skipped - after.failed, after.pending)
    }

    @Test
    fun `complete run reaches terminal when every item is reconciled, and is no-op on re-flip`() {
        val run = newRun("e", listOf(q("m.txt")))
        val item = store.claimStaleItems(t, run.id, 10, stale, cap)[0]
        store.markRunning(t, run.id)
        store.finishItem(t, run.id, item.id, BulkImportStore.ITEM_SKIPPED, null, "SOURCE_ITEM_GONE")
        store.completeRun(t, run.id, null)
        assertEquals(BulkImportStore.RUN_COMPLETED, store.run(t, run.id).status)
        // A late second tick must NOT re-flip a terminal run.
        store.completeRun(t, run.id, null)
        assertEquals(BulkImportStore.RUN_COMPLETED, store.run(t, run.id).status)
    }

    @Test
    fun `a terminal failed run is FAILED with the run-level error`() {
        val run = newRun("f", listOf(q("n.txt")))
        store.markRunning(t, run.id)
        store.completeRun(t, run.id, "the run itself aborted")
        val done = store.run(t, run.id)
        assertEquals(BulkImportStore.RUN_FAILED, done.status)
        assertEquals("the run itself aborted", done.lastError)
    }

    @Test
    fun `hasRedrivableItems is true only for a retryable storage failure under the attempt cap`() {
        val run = newRun("g", listOf(q("r1"), q("r2"), q("r3")))
        val claimed = store.claimStaleItems(t, run.id, 10, stale, cap).associateBy { it.itemKey }
        val i1 = claimed.getValue("r1")
        val i2 = claimed.getValue("r2")
        val i3 = claimed.getValue("r3")
        store.finishItem(t, run.id, i1.id, BulkImportStore.ITEM_FAILED, null, "STORAGE_UPLOAD_FAILED: blip")
        store.finishItem(t, run.id, i2.id, BulkImportStore.ITEM_FAILED, null, "SOURCE_ITEM_GONE") // terminal, not retryable
        // i3 stays re-drivable (STORAGE_)
        store.finishItem(t, run.id, i3.id, BulkImportStore.ITEM_FAILED, null, "STORAGE_READ_FAILED: io")
        assertTrue(store.hasRedrivableItems(t, run.id, cap))

        // Burn the cap: i1 + i3 already retried (attempts 1); simulate the
        // last re-drive failing for both → attempts reach the cap.
        jdbc.update(
            "UPDATE tenant_common.bulk_import_items SET attempts = ? WHERE import_id = ? AND status = 'FAILED' AND last_error LIKE 'STORAGE_%'",
            cap, run.id
        )
        assertFalse(store.hasRedrivableItems(t, run.id, cap), "no re-drive past the attempt cap")
    }

    @Test
    fun `the reconciliation report lists failed and skipped items with their reasons`() {
        val run = newRun("h", listOf(q("ok"), q("nope"), q("boom")))
        // created_at can tie on H2 (NOW() to the ms) → never rely on claim
        // ordering; select by item key.
        val claimed = store.claimStaleItems(t, run.id, 10, stale, cap).associateBy { it.itemKey }
        val ok = claimed.getValue("ok")
        val nope = claimed.getValue("nope")
        val boom = claimed.getValue("boom")
        store.markRunning(t, run.id)
        store.finishItem(t, run.id, ok.id, BulkImportStore.ITEM_CAPTURED, UUID.randomUUID(), null)
        store.finishItem(t, run.id, nope.id, BulkImportStore.ITEM_SKIPPED, null, "CONTENT_ALREADY_CAPTURED")
        store.finishItem(t, run.id, boom.id, BulkImportStore.ITEM_FAILED, null, "STORAGE_UPLOAD_FAILED: x")
        val rep = store.reconciliationReport(t, run.id)
        assertEquals(run.total, rep["total"])
        assertEquals(1, rep["captured"])
        assertEquals(1, rep["skipped"])
        assertEquals(1, rep["failed"])
        val skipped = rep["skippedItems"] as List<Map<*, *>>
        assertEquals("nope", skipped.single()["item"])
        assertEquals("CONTENT_ALREADY_CAPTURED", skipped.single()["reason"])
    }

    @Test
    fun `the portable cross-tenant drain claim groups rows per tenant + firm + run`() {
        // Two runs in two tenants, one item each, both with a stale claim.
        val runA = newRun("drainA", listOf(q("da")))
        val runB = store.createRun(
            ConnectorTestData.u(ConnectorTestData.OTHER_TENANT), f, "drainB", "BULK",
            clientFile, null, listOf(q("db"))
        )
        val itemA = store.claimStaleItems(t, runA.id, 10, stale, cap)[0]
        val itemB = store.claimStaleItems(ConnectorTestData.u(ConnectorTestData.OTHER_TENANT), runB.id, 10, stale, cap)[0]
        jdbc.update("UPDATE tenant_common.bulk_import_items SET claimed_at = ? WHERE id IN (?, ?)",
            Timestamp.from(Instant.now().minus(Duration.ofHours(1))), itemA.id, itemB.id)

        val claims = store.drainClaimStale(maxItems = 10, staleAfter = stale, maxItemRetries = cap)
        assertEquals(2, claims.size, "one claim per (tenant, firm, run)")
        val byTenant = claims.associate { it.tenantId.toString() to it.runId }
        assertEquals(runA.id, byTenant[ConnectorTestData.TENANT])
        assertEquals(runB.id, byTenant[ConnectorTestData.OTHER_TENANT])
    }

    @Test
    fun `run and item reads are scoped to their own tenant`() {
        val run = newRun("iso", listOf(q("i")))
        assertThrows<IllegalArgumentException> { store.run(ConnectorTestData.u(ConnectorTestData.OTHER_TENANT), run.id) }
        assertEquals(0, store.items(ConnectorTestData.u(ConnectorTestData.OTHER_TENANT), run.id, null, 10).size)
        assertEquals(0, store.claimStaleItems(ConnectorTestData.u(ConnectorTestData.OTHER_TENANT), run.id, 10, stale, cap).size)
    }
}
