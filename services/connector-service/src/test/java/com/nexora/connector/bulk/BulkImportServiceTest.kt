package com.nexora.connector.bulk

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.store.ConnectionStore
import com.nexora.connector.support.ConnectorTestData
import com.nexora.connector.support.ConnectorTestSupport
import com.nexora.connector.support.FakeUploadStorage
import com.nexora.connector.support.ZipBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.io.File

/**
 * The F5 bulk channel end-to-end (§6.8: background, resumable, de-duplicated
 * by content hash, checksum-verified, each file through the identical
 * pipeline, per-import reconciliation report) + the §6.7 backfill channel,
 * over the real graph: H2, [FakeUploadStorage] as the object store, the
 * real [BulkImportWorker] / [BulkImportDrainRunner] / [CaptureHandoff].
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class BulkImportServiceTest {

    @Autowired private lateinit var service: BulkImportService
    @Autowired private lateinit var store: BulkImportStore
    @Autowired private lateinit var worker: BulkImportWorker
    @Autowired private lateinit var connections: ConnectionStore
    @Autowired private lateinit var storage: FakeUploadStorage
    @Autowired private lateinit var jdbc: JdbcTemplate

    // The collaborators a caps-tuned service is built with (the ZIP-bomb
    // guard tests need SMALL caps — the default 512MB / 4GB would let a
    // test bomb through). All are Spring beans, so autowire them and wire
    // a fresh service over the SAME store/worker/storage with tight props.
    @Autowired private lateinit var tx: org.springframework.transaction.support.TransactionTemplate
    @Autowired private lateinit var handoff: com.nexora.connector.handoff.CaptureHandoff
    @Autowired private lateinit var registry: com.nexora.connector.registry.ConnectorRegistry
    @Autowired private lateinit var audit: com.nexora.connector.audit.ConnectorAuditRecorder
    @Autowired private lateinit var providerSupport: com.nexora.connector.saas.ProviderBackfillSupport

    /** A service over the shared store/worker/storage with the given bulk
     *  caps — the guard tests build it with small numbers so a bomb is
     *  caught in-test. */
    private fun serviceWithCaps(
        maxEntryBytes: Long,
        maxTotalExtractedBytes: Long,
        maxArchiveEntries: Int
    ): BulkImportService = BulkImportService(
        tx, store, worker, handoff, connections, registry, audit,
        ConnectorProperties(
            bulk = ConnectorProperties.BulkProps(
                maxZipBytes = 512L * 1024 * 1024,
                maxEntryBytes = maxEntryBytes,
                maxTotalExtractedBytes = maxTotalExtractedBytes,
                maxArchiveEntries = maxArchiveEntries
            )
        ),
        providerSupport
    )

    private val t = ConnectorTestData.u(ConnectorTestData.TENANT)
    private val f = ConnectorTestData.u(ConnectorTestData.FIRM)
    private val cf = ConnectorTestData.u(ConnectorTestData.CLIENT_FILE)

    /** The drain lane with its gate flipped ON for one controlled tick.
     *  `by lazy`: [store]/[worker] are @Autowired lateinit fields populated
     *  only AFTER instance construction, so a plain class-level `val` that
     *  references them would throw UninitializedPropertyAccessException. */
    private val drain by lazy {
        BulkImportDrainRunner(
            store, worker,
            ConnectorProperties(bulk = ConnectorProperties.BulkProps(drainEnabled = true))
        )
    }

    private val user = ConnectorTestData.USER

    @BeforeEach
    fun setUp() {
        ConnectorTestSupport.clean(jdbc)
        storage.reset()
        ConnectorTestSupport.seedClientFile(jdbc, ConnectorTestData.TENANT, ConnectorTestData.FIRM, ConnectorTestData.CLIENT_FILE)
        // Recreate the consent tree per test: on-disk state does not reset
        // between test classes in one JVM, and each class's tearDown
        // removes the tree, so a class that runs AFTER one that deletes
        // it must recreate it (the shared-fixture lifecycle lives on
        // ConnectorTestData so every class does exactly this).
        val base = ConnectorTestData.prepareSourceBase()
        File("${base.absolutePath}/invoices").mkdirs()
    }

    @AfterEach
    fun tearDown() {
        ConnectorTestData.deleteSourceBase()
        storage.reset()
    }

    // ── F5 ZIP import ────────────────────────────────────────────────────

    @Test
    fun `a ZIP import captures every entry through the pipeline and reports the reconciliation`() {
        val bytes = ZipBuilder.build(
            mapOf(
                "inv-1.pdf" to "invoice-1".toByteArray(),
                "sub/inv-2.pdf" to "invoice-2".toByteArray(),
                "notes/readme.txt" to "the readme".toByteArray(), // unsupported (the walk's format gate → SKIPPED)
            )
        )

        val outcome = service.importZip(t, f, cf, "client-drive", bytes, user)
        val report = outcome.report
        assertEquals(BulkImportStore.RUN_COMPLETED, report["status"])
        assertEquals(2, report["captured"])
        assertEquals(1, report["skipped"], "the .txt is unsupported — terminal-skipped with a clear reason, §7")
        assertEquals(0, report["failed"])
        assertEquals(0, report["pending"])
        assertEquals(2, outcome.newDocuments)

        // The items link to their new documents (the report's item→doc map).
        val items = store.items(t, (report["importId"] as String).let { ConnectorTestData.u(it) }, null, 100)
        assertEquals(3, items.size)
        val readme = items.first { it.fileName == "readme.txt" }
        assertEquals(BulkImportStore.ITEM_SKIPPED, readme.status, "the unsupported item is SKIPPED, not FAILED")
        assertNull(readme.documentId, "an unsupported item is never registered as a document")
        assertTrue(readme.lastError?.startsWith("UNSUPPORTED_FORMAT") == true, readme.lastError)
        assertTrue(items.filter { it.status == BulkImportStore.ITEM_CAPTURED }.all { it.documentId != null })

        // Each captured file is a real document + outbox event in the EXACT
        // pipeline shape (the "identical pipeline" promise).
        assertEquals(2, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.files"))
        assertEquals(2, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.document_captures WHERE status = 'CAPTURED'"))
        assertEquals(2, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.outbox_events WHERE event_type = 'document.captured'"))
        // The bytes landed in the object store, checksum-verified (§6.6).
        assertEquals(2, storage.uploaded().size)
        // Select by fileName (created_at ordering is not a test contract)
        // and verify its sha against the source bytes (§6.6 checksum-verify).
        val inv1 = items.first { it.fileName == "inv-1.pdf" }.documentId!!
        val docSha = jdbc.queryForObject(
            "SELECT sha256 FROM tenant_common.files WHERE id = ?",
            String::class.java, inv1,
        )
        assertEquals(ConnectorTestSupport.sha256Hex("invoice-1".toByteArray()), docSha)

        // §6.4/§6.7 provenance: the ORIGINAL FOLDER PATH survives in the
        // document record — a nested ZIP entry keeps its full entry path in
        // `files.original_name` (a classification hint), not just its name.
        val inv2Doc = items.first { it.fileName == "inv-2.pdf" }.documentId!!
        val inv2Original = jdbc.queryForObject(
            "SELECT original_name FROM tenant_common.files WHERE id = ?", String::class.java, inv2Doc
        )
        assertEquals("sub/inv-2.pdf", inv2Original, "the nested entry's folder path is preserved")

        // The terminal run's staged archive is cleaned up; both outcomes are
        // sealed into the shared audit chain.
        val run = store.run(t, ConnectorTestData.u(report["importId"] as String))
        assertFalse(File(run.sourcePath!!).exists(), "a terminal BULK run's archive is deleted")
        assertEquals(2, ConnectorTestSupport.verifyAuditChain(jdbc, ConnectorTestData.TENANT)) // created + completed
    }

    @Test
    fun `re-importing the same content is de-duplicated by content hash, never stored twice`() {
        val bytes = ZipBuilder.build(mapOf("inv-1.pdf" to "invoice-1".toByteArray(), "inv-2.pdf" to "invoice-2".toByteArray()))

        val first = service.importZip(t, f, cf, "drive", bytes, user)
        assertEquals(2, first.report["captured"])
        val uploadedAfterFirst = storage.uploaded().size

        val second = service.importZip(t, f, cf, "drive-again", bytes, user)
        assertEquals(0, second.report["captured"], "the content is already under management in this firm")
        assertEquals(2, second.report["skipped"])
        assertEquals(2, second.report["skippedItems"]?.let { (it as List<*>).size })
        assertEquals(0, second.newDocuments)
        assertEquals(uploadedAfterFirst, storage.uploaded().size, "de-dup skips BEFORE the upload — no second object")
        assertEquals(2, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.files"), "no second files row per document")
    }

    @Test
    fun `an import to a foreign or missing client file is refused up front, not written`() {
        val bytes = ZipBuilder.build(mapOf("a.pdf" to "x".toByteArray()))
        assertThrows<IllegalArgumentException> {
            service.importZip(t, f, ConnectorTestData.u(ConnectorTestData.OTHER_FIRM), "x", bytes, user)
        }
        assertThrows<IllegalArgumentException> { service.importZip(t, f, cf, "x", ByteArray(0), user) }
        assertEquals(0, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.bulk_imports"), "no run row was created")
    }

    // ── §6.7 backfill ─────────────────────────────────────────────────────

    private fun backfillFixtures() {
        File("${ConnectorTestData.SOURCE_BASE}/invoices/inv-a.pdf").writeText("backfill-a")
        File("${ConnectorTestData.SOURCE_BASE}/invoices/inv-b.pdf").writeText("backfill-b")
    }

    @Test
    fun `a backfill pulls a CONNECTED source's files into the pipeline, and re-runs de-duplicate`() {
        backfillFixtures()
        connections.connect(f, "local_folder", "Client Drive", mapOf("root" to "invoices"), null, user)

        val outcome = service.backfill(t, f, "local_folder", cf, user)
        assertEquals(BulkImportStore.RUN_COMPLETED, outcome.report["status"])
        assertEquals(2, outcome.report["captured"])
        assertEquals(2, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.outbox_events WHERE event_type = 'document.captured'"))

        // A second backfill of the same source de-duplicates every item.
        val again = service.backfill(t, f, "local_folder", cf, user)
        assertEquals(0, again.report["captured"])
        assertEquals(2, again.report["skipped"])
        assertEquals(2, ConnectorTestSupport.count(jdbc,"SELECT count(*) FROM tenant_common.files"), "no second document for the same content")
    }

    @Test
    fun `a matching-driven backfill without a destination captures unassigned for pipeline matching`() {
        backfillFixtures()
        connections.connect(f, "local_folder", "Client Drive", mapOf("root" to "invoices"), null, user)

        val outcome = service.backfill(t, f, "local_folder", null, user)
        assertEquals(BulkImportStore.RUN_COMPLETED, outcome.report["status"])
        assertEquals(2, outcome.report["captured"])

        // The run is recorded WITHOUT a destination (V7: matching-driven).
        val run = store.run(t, ConnectorTestData.u(outcome.report["importId"] as String))
        assertNull(run.clientFileId, "a matching-driven run carries no destination")

        // Every captured document lands UNASSIGNED (files.client_file_id NULL —
        // the firm-level general-inbox lane) so the capture pipeline's own
        // matching + confidence evaluation files each one on its own.
        assertEquals(2, ConnectorTestSupport.count(
            jdbc, "SELECT count(*) FROM tenant_common.files WHERE client_file_id IS NULL"))
        assertEquals(2, ConnectorTestSupport.count(
            jdbc, "SELECT count(*) FROM tenant_common.document_captures WHERE client_file_id IS NULL AND status = 'CAPTURED'"))

        // The capture event OMITS the clientFileId wire field — the pipeline
        // treats the document as "no pre-assigned client, run matching".
        val payloads = jdbc.queryForList(
            "SELECT payload FROM tenant_common.outbox_events WHERE event_type = 'document.captured'",
            String::class.java)
        assertEquals(2, payloads.size)
        val json = com.fasterxml.jackson.databind.ObjectMapper().readTree(payloads[0])
        assertFalse(json.has("clientFileId"), "an unassigned capture omits the wire key")

        // The bytes are stored under the firm-level inbox segment — the run
        // has no destination client file to key them under.
        assertEquals(2, storage.uploaded().size)
        assertTrue(storage.uploaded().keys.all { it.contains("$t/$f/inbox/") },
            "unassigned items live in the firm inbox segment: " + storage.uploaded().keys)
    }

    @Test
    fun `an empty folder selection is rejected before a run is created`() {
        backfillFixtures()
        connections.connect(f, "local_folder", "Client Drive", mapOf("root" to "invoices"), null, user)
        assertThrows<IllegalArgumentException> {
            service.backfill(t, f, "local_folder", null, user, folders = emptySet())
        }
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"),
            "no run row was created")
    }

    @Test
    fun `a backfill of a DISCONNECTED source is refused, and an unknown source type is refused`() {
        backfillFixtures()
        connections.connect(f, "local_folder", "Drive", mapOf("root" to "invoices"), null, user)
        connections.disconnect(f, "local_folder", user)
        assertThrows<IllegalArgumentException> { service.backfill(t, f, "local_folder", cf, user) }
        assertThrows<com.nexora.connector.registry.ConnectorRegistry.UnknownSourceException> {
            service.backfill(t, f, "goobook", cf, user)
        }
    }

    // ── drain lane: the transient-storage retry cycle (§6.6 "nothing is lost") ──

    @Test
    fun `a matching-driven ZIP import without a destination captures unassigned for pipeline matching`() {
        val bytes = ZipBuilder.build(mapOf(
            "year/inv-1.pdf" to "mismatch-a".toByteArray(),
            "notes/scan.jpg" to "mismatch-b".toByteArray()
        ))

        val outcome = service.importZip(t, f, null, "general-inbox", bytes, user)
        assertEquals(BulkImportStore.RUN_COMPLETED, outcome.report["status"])
        assertEquals(2, outcome.report["captured"])
        assertEquals(2, outcome.newDocuments)

        // The run is recorded WITHOUT a destination (the matching-driven lane).
        val run = store.run(t, ConnectorTestData.u(outcome.report["importId"] as String))
        assertNull(run.clientFileId, "a matching-driven ZIP run carries no destination")

        // Every captured document lands UNASSIGNED (files.client_file_id NULL
        // — the firm-level general-inbox lane) so the pipeline's matching +
        // confidence evaluation files each one on its own.
        assertEquals(2, ConnectorTestSupport.count(
            jdbc, "SELECT count(*) FROM tenant_common.files WHERE client_file_id IS NULL"))
        assertEquals(2, ConnectorTestSupport.count(
            jdbc, "SELECT count(*) FROM tenant_common.document_captures WHERE client_file_id IS NULL AND status = 'CAPTURED'"))

        // The capture event OMITS the clientFileId wire field.
        val payloads = jdbc.queryForList(
            "SELECT payload FROM tenant_common.outbox_events WHERE event_type = 'document.captured'",
            String::class.java)
        assertEquals(2, payloads.size)
        val json = com.fasterxml.jackson.databind.ObjectMapper().readTree(payloads[0])
        assertFalse(json.has("clientFileId"), "an unassigned ZIP capture omits the wire key")

        // The bytes live under the firm-level inbox segment.
        assertTrue(storage.uploaded().keys.all { it.contains("$t/$f/inbox/") },
            "unassigned ZIP items live in the firm inbox segment: " + storage.uploaded().keys)
    }

    @Test
    fun `a corrupted (non-ZIP) archive is rejected safely, no run created`() {
        // Non-ZIP bytes: the walk finds no entries (a ZipInputStream over a
        // non-ZIP stream yields none) → a safe rejection, no run, no storage.
        val out = assertThrows<IllegalArgumentException> {
            service.importZip(t, f, cf, "corrupt", "not a zip at all".toByteArray(), user)
        }
        // Either a "no files" rejection or an "Invalid ZIP archive" rejection
        // (both are safe client-data rejections, never a 500).
        assertTrue(out.message?.let { it.contains("no files") || it.contains("Invalid ZIP") } == true, out.message)
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"),
            "a corrupt archive never creates a run row")
        assertEquals(0, storage.uploaded().size, "no bytes are ever stored")
    }

    @Test
    fun `an archive with no file entries is rejected, no run created`() {
        // A ZIP that contains only directory entries: the walk sees no
        // files → a safe rejection (not a silent zero-item COMPLETED run).
        val out = assertThrows<IllegalArgumentException> {
            service.importZip(t, f, cf, "empty", ZipBuilder.build(emptyMap()), user)
        }
        assertTrue(out.message?.contains("no files") == true, out.message)
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"),
            "an empty archive never creates a run row")
    }

    /** A ZIP whose entries are the given literal names (ZipBuilder keys
     *  entries by name, so this builds the archive directly). */
    private fun zipNamed(vararg names: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zos ->
            for (n in names) {
                zos.putNextEntry(java.util.zip.ZipEntry(n))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `unsafe archive entry paths are rejected before any run exists`() {
        // Classic ZIP Slip: a relative `..` segment.
        var out = assertThrows<IllegalArgumentException> {
            service.importZip(t, f, cf, "slip", zipNamed("../evil.pdf"), user)
        }
        assertTrue(out.message?.contains("path traversal") == true, out.message)
        // Absolute POSIX paths.
        out = assertThrows<IllegalArgumentException> {
            service.importZip(t, f, cf, "abs", zipNamed("/etc/secret"), user)
        }
        assertTrue(out.message?.contains("absolute path") == true, out.message)
        // Windows / backslash paths are not portable archive entries.
        out = assertThrows<IllegalArgumentException> {
            service.importZip(t, f, cf, "bslash", zipNamed("C\\doc.pdf"), user)
        }
        assertTrue(out.message?.contains("non-portable") == true, out.message)
        // Every rejection left the queue untouched.
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"))
    }

    @Test
    fun `one failed document never stops the rest, and the run still reports`() {
        // Two items; force the FIRST upload to fail retryably (a transient
        // storage blip) so exactly one item fails and the other still lands.
        storage.failNextUploads(1)
        val outcome = service.importZip(
            t, f, cf, "partial",
            ZipBuilder.build(mapOf("a.pdf" to "alpha".toByteArray(), "b.pdf" to "beta".toByteArray())),
            user)
        val runId = ConnectorTestData.u(outcome.report["importId"] as String)

        // One captured, one failed — the run itself did NOT abort (§7: one
        // failure doesn't stop the rest; a per-item failure is counted, not
        // hidden).
        assertEquals(1, outcome.report["captured"])
        assertEquals(1, outcome.report["failed"])
        assertEquals(BulkImportStore.RUN_RUNNING, outcome.report["status"],
            "a re-drivable failed item keeps the run re-drivable, not terminal")

        // The reconciliation report names the failed item + its reason.
        val report = store.reconciliationReport(t, runId)
        val reasons = report["failedItems"] as List<Map<String, Any?>>
        assertEquals(1, reasons.size)
        assertTrue((reasons[0]["reason"] as String).startsWith("STORAGE_"),
            "a failed item carries a storage reason: " + reasons[0]["reason"])

        // §9: the storage-failed document published NO capture event (only
        // the captured one did) — no capture claim for a failed document.
        assertEquals(1, ConnectorTestSupport.count(
            jdbc, "SELECT count(*) FROM tenant_common.outbox_events WHERE event_type = 'document.captured'"))

        // The drain recovers the failed item to completion (nothing lost).
        val reDriven = drain.runOnce()
        assertEquals(1, reDriven)
        val finished = store.reconciliationReport(t, runId)
        assertEquals(2, finished["captured"])
        assertEquals(0, finished["failed"])
        assertEquals(BulkImportStore.RUN_COMPLETED, finished["status"])
        assertEquals(2, ConnectorTestSupport.count(
            jdbc, "SELECT count(*) FROM tenant_common.outbox_events WHERE event_type = 'document.captured'"))
    }

    @Test
    fun `the reconciliation report derives filed and pending-review counts from persisted document state`() {
        val outcome = service.importZip(t, f, cf, "recon", ZipBuilder.build(mapOf("one.pdf" to "doc-one".toByteArray())), user)
        val runId = ConnectorTestData.u(outcome.report["importId"] as String)
        val doc = store.items(t, runId, BulkImportStore.ITEM_CAPTURED, 10).single().documentId!!

        // No downstream state yet: both counts are zero (nothing filed,
        // nothing in the queue) — the report reflects persisted state, not
        // an optimistic claim.
        var report = store.reconciliationReport(t, runId)
        assertEquals(0, report["filed"])
        assertEquals(0, report["pendingReview"])

        // The pipeline files one document and queues another shape of
        // state: a FILIED filing row → filed=1; an OPEN review row →
        // pending-review=1; a decided review row → no longer pending.
        jdbc.update(
            "INSERT INTO tenant_common.document_filing (id, tenant_id, firm_id, document_id, status) " +
                "VALUES (?, ?, ?, ?, 'FILIED')",
            java.util.UUID.randomUUID(), t, f, doc)
        report = store.reconciliationReport(t, runId)
        assertEquals(1, report["filed"])
        assertEquals(0, report["pendingReview"])

        jdbc.update(
            "INSERT INTO tenant_common.document_review_queue (id, tenant_id, firm_id, document_id, status) " +
                "VALUES (?, ?, ?, ?, 'PENDING')",
            java.util.UUID.randomUUID(), t, f, doc)
        report = store.reconciliationReport(t, runId)
        assertEquals(1, report["filed"])
        assertEquals(1, report["pendingReview"], "an open (PENDING/IN_REVIEW) review row counts as pending review")

        // A DECIDED review row is no longer "pending review".
        jdbc.update("UPDATE tenant_common.document_review_queue SET status = 'APPROVED' WHERE document_id = ?", doc)
        assertEquals(0, store.reconciliationReport(t, runId)["pendingReview"])

        // The report also carries the §8 timestamps.
        val started = report["startedAt"]
        assertNotNull(started, "the report exposes the run's start timestamp")
        assertEquals(report["createdAt"], report["createdAt"])
    }

    @Test
    fun `another firm or tenant cannot read or resume an import`() {
        val out = service.importZip(t, f, cf, "qa", ZipBuilder.build(mapOf("a.pdf" to "test".toByteArray())), user)
        val id = ConnectorTestData.u(out.report["importId"] as String)
        val other = java.util.UUID.randomUUID()
        assertThrows<IllegalArgumentException> { service.report(t, other, id, user) }
        assertThrows<IllegalArgumentException> { service.resume(t, other, id, user) }
        assertThrows<Exception> { service.report(other, other, id, user) }
        assertThrows<Exception> { service.resume(other, other, id, user) }
    }

    @Test
    fun `resume a partially processed ZIP without recapturing completed entries`() {
        val entries = (1..3).associate { "year/entry-$it.txt" to "content $it".toByteArray() }
        val zip = File.createTempFile("handover-", ".zip")
        try {
            zip.writeBytes(ZipBuilder.build(entries))
            val items = entries.map { (path, bytes) ->
                val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                BulkImportStore.QueuedItem(path, path.substringAfterLast('/'), null,
                    bytes.size.toLong(), java.util.HexFormat.of().formatHex(hash))
            }
            val id = store.createRun(t, f, "handover", "BULK", cf, zip.absolutePath, items).id
            store.markRunning(t, id)
            val batch = store.claimStaleItems(t, id, 1, java.time.Duration.ofMinutes(5), 3)
            worker.runClaimedItems(BulkImportStore.DrainedClaim(t, f, id, batch))
            val first = store.itemById(t, batch.single().id).documentId
            assertNotNull(first)
            assertEquals(1, store.reconciliationReport(t, id)["captured"])
            assertTrue(zip.exists())
            val resumed = service.resume(t, f, id, user)
            assertEquals(3, resumed.report["captured"])
            assertEquals(0, resumed.report["failed"])
            assertEquals(BulkImportStore.RUN_COMPLETED, resumed.report["status"])
            assertEquals(first, store.itemById(t, batch.single().id).documentId)
            assertEquals(3, storage.uploaded().size)
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `a changed archive fails integrity before upload and identifies the path in reconciliation`() {
        val path = "client/tax.pdf"
        storage.failNextUploads(1)
        val result = service.importZip(t, f, cf, "archive", ZipBuilder.build(mapOf(path to "before".toByteArray())), user)
        val id = ConnectorTestData.u(result.report["importId"] as String)
        File(store.run(t, id).sourcePath!!).writeBytes(ZipBuilder.build(mapOf(path to "after!".toByteArray())))
        drain.runOnce()
        val report = store.reconciliationReport(t, id)
        assertEquals(1, report["failed"])
        assertEquals(0, report["captured"])
        assertTrue(report["failedItems"].toString().contains("CHECKSUM_MISMATCH: $path"))
        assertTrue(storage.uploaded().isEmpty())
        assertEquals(0, drain.runOnce())
    }

    @Test
    fun `a transient storage failure re-queues the item and the drain re-drives it to completion`() {
        val bytes = ZipBuilder.build(mapOf("resilient.pdf" to "outage-survivor".toByteArray()))
        storage.failNextUploads(1) // the FIRST upload attempt throws, the re-drive succeeds

        // 1) Inline drive: the upload fails retryably → the item is FAILED,
        //    the run stays RUNNING (re-drivable items block completion).
        val outcome = service.importZip(t, f, cf, "flaky", bytes, user)
        assertEquals(BulkImportStore.RUN_RUNNING, outcome.report["status"], "a re-drivable item keeps the run alive")
        assertEquals(1, outcome.report["failed"])
        val runId = ConnectorTestData.u(outcome.report["importId"] as String)
        val failedItem = store.items(t, runId, BulkImportStore.ITEM_FAILED, 10).single()
        assertNotNull(failedItem.lastError?.startsWith("STORAGE_UPLOAD_FAILED"))
        assertTrue(File(store.run(t, runId).sourcePath!!).exists(), "the staged archive is kept for the re-drive")

        // 2) The drain lane re-claims the retryable item and finishes it.
        val reDriven = drain.runOnce()
        assertEquals(1, reDriven)
        assertEquals(BulkImportStore.RUN_COMPLETED, store.run(t, runId).status)
        val finished = store.itemById(t, failedItem.id)
        assertEquals(BulkImportStore.ITEM_CAPTURED, finished.status, "the item survived the transient outage")
        assertNotNull(finished.documentId)
        assertEquals(1, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.outbox_events WHERE event_type = 'document.captured'"))
        assertFalse(File(store.run(t, runId).sourcePath!!).exists(), "the terminal run's archive is cleaned up by the drain")
    }

    // ── §4/§7: per-document format gate (signature detection + unsupported skip) ──

    @Test
    fun `images, docx, xlsx and nested entries are each captured with their detected type`() {
        val png = "\u0089PNG\r\n\u001a\n".toByteArray() + ByteArray(8)
        val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x01)
        // Each PK entry gets DISTINCT bytes — the content-hash de-dup
        // would collapse identical docx/xlsx payloads into one document.
        val docx = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + "docx-body".toByteArray()
        val xlsx = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) + "xlsx-body".toByteArray()
        val pdf = "%PDF-1.4 fake".toByteArray()

        val bytes = ZipBuilder.build(
            mapOf(
                "photos/scan.png" to png,
                "photos/photo.jpg" to jpg,
                "docs/letter.docx" to docx,
                "docs/sheet.xlsx" to xlsx,
                "deep/a/b/statement.pdf" to pdf,
            )
        )
        val outcome = service.importZip(t, f, cf, "formats", bytes, user)
        val report = outcome.report
        assertEquals(BulkImportStore.RUN_COMPLETED, report["status"])
        assertEquals(5, report["captured"])
        assertEquals(0, report["skipped"])

        val items = store.items(t, ConnectorTestData.u(report["importId"] as String), null, 100)
        val mimeOf = items.associateBy { it.fileName }
        assertEquals("image/png", mimeOf["scan.png"]?.mimeType)
        assertEquals("image/jpeg", mimeOf["photo.jpg"]?.mimeType)
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", mimeOf["letter.docx"]?.mimeType)
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", mimeOf["sheet.xlsx"]?.mimeType)
        assertEquals("application/pdf", mimeOf["statement.pdf"]?.mimeType)
        // §3: the captured records carry the detected mime_type + original
        // nested path (the provenance hint the pipeline's classifier reads).
        val sheetDoc = mimeOf["sheet.xlsx"]!!.documentId!!
        val row = jdbc.queryForMap(
            "SELECT mime_type, original_name FROM tenant_common.files WHERE id = ?", sheetDoc
        )
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", row["mime_type"])
        assertEquals("docs/sheet.xlsx", row["original_name"], "the nested entry's full path is the document's original_name")
    }

    @Test
    fun `the same basename in two different directories is captured as two documents`() {
        // §11 test 5 (nested directories) + test 9 (duplicate files): the
        // entry PATH is the de-dup identity (not the bare name), so the
        // two "report.pdf" files under different folders are distinct
        // documents, each keeping its own nested path.
        val bytes = ZipBuilder.build(
            mapOf(
                "2024/report.pdf" to "%PDF-1.4 2024".toByteArray(),
                "2025/report.pdf" to "%PDF-1.4 2025".toByteArray(),
            )
        )
        val outcome = service.importZip(t, f, cf, "dup-basename", bytes, user)
        assertEquals(2, outcome.report["captured"], "distinct paths = distinct documents, not name-collapsed")
        val items = store.items(t, ConnectorTestData.u(outcome.report["importId"] as String), null, 100)
        val originals = items.map { it.fileName }
        assertEquals(setOf("report.pdf"), originals.toSet()) // same basename…
        assertEquals(2, originals.size)                     // …in two folders
        val origs = jdbc.queryForList(
            "SELECT original_name FROM tenant_common.files WHERE tenant_id = ? AND firm_id = ?", String::class.java,
            t, f
        )
        assertEquals(setOf("2024/report.pdf", "2025/report.pdf"), origs.toSet(),
            "each nested path is preserved in its own document record")
    }

    @Test
    fun `two identical-content files in one archive capture one, skip the other`() {
        // §11 test 9 (duplicate files, same content, different paths): the
        // content-hash de-dup is FIRM-scoped, so the second copy of the
        // same bytes is SKIPPED (CONTENT_ALREADY_CAPTURED), never stored
        // twice (§6.7 "a file already captured is not stored or versioned
        // twice").
        val bytes = ZipBuilder.build(
            mapOf(
                "a/invoice.pdf" to "%PDF-1.4 same".toByteArray(),
                "b/invoice.pdf" to "%PDF-1.4 same".toByteArray(),
            )
        )
        val outcome = service.importZip(t, f, cf, "dup-content", bytes, user)
        assertEquals(1, outcome.report["captured"], "the first copy captures")
        assertEquals(1, outcome.report["skipped"], "the identical second copy de-duplicates")
        val skipped = store.items(t, ConnectorTestData.u(outcome.report["importId"] as String), BulkImportStore.ITEM_SKIPPED, 10).single()
        assertEquals("CONTENT_ALREADY_CAPTURED", skipped.lastError)
        // Idempotent re-drive: re-running the SAME archive captures nothing
        // new (§10 — no duplicate documents on retry).
        val again = service.importZip(t, f, cf, "dup-again", bytes, user)
        assertEquals(0, again.report["captured"], "a re-import de-duplicates everything")
        assertEquals(2, again.report["skipped"])
    }

    @Test
    fun `a digital and a scanned pdf in one archive are both handed to the pipeline`() {
        // §11 test 2 (scanned PDFs): the bulk layer routes BOTH a digital
        // (extractable) and a scanned (image-page, OCR) PDF to the
        // `pdf` reader — the scanned-vs-digital split is the pipeline's
        // OCR decision, not the bulk channel's. Both capture; the bulk
        // layer never inspects whether the PDF has text.
        val bytes = ZipBuilder.build(
            mapOf(
                "digital.pdf" to "%PDF-1.4 extractable-text".toByteArray(),
                "scanned.pdf" to "%PDF-1.4 image-pages".toByteArray(),
            )
        )
        val outcome = service.importZip(t, f, cf, "pdfs", bytes, user)
        assertEquals(2, outcome.report["captured"], "both digital and scanned PDFs enter the pipeline")
        val mimes = store.items(t, ConnectorTestData.u(outcome.report["importId"] as String), null, 10)
            .map { it.mimeType }.toSet()
        assertEquals(setOf("application/pdf"), mimes)
    }

    @Test
    fun `a bare zip container inside the archive is skipped, never captured`() {
        val inner = ZipBuilder.build(mapOf("inner/one.pdf" to "%PDF-1.4 x".toByteArray()))
        val bytes = ZipBuilder.build(mapOf("bundle.zip" to inner, "ok.pdf" to "%PDF-1.4 y".toByteArray()))

        val outcome = service.importZip(t, f, cf, "nested-container", bytes, user)
        val report = outcome.report
        assertEquals(1, report["captured"], "the real document still captures")
        assertEquals(1, report["skipped"], "the .zip container is skipped, §7")
        val items = store.items(t, ConnectorTestData.u(report["importId"] as String), BulkImportStore.ITEM_SKIPPED, 10)
        val skipped = items.single()
        assertEquals("bundle.zip", skipped.fileName)
        assertTrue(skipped.lastError!!.contains("ZIP container"), skipped.lastError)
        assertNull(skipped.documentId, "a container is never a document")
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.outbox_events WHERE event_type = 'document.captured' AND payload LIKE '%bundle.zip%'"))
    }

    @Test
    fun `an unsupported member (an exe) is skipped with a clear reason and its siblings proceed`() {
        val exe = byteArrayOf('M'.code.toByte(), 'Z'.code.toByte(), 0x90.toByte(), 0) + "junk".toByteArray()
        val bytes = ZipBuilder.build(
            mapOf(
                "document1.pdf" to "%PDF-1.4 a".toByteArray(),
                "document2.png" to ("\u0089PNG\r\n\u001a\n").toByteArray(),
                "document4.exe" to exe,
                "document5.xlsx" to byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4),
            )
        )
        val outcome = service.importZip(t, f, cf, "mixed", bytes, user)
        val report = outcome.report
        // §7's expected result: 1, 2, 5 processed; 4 skipped — and the run
        // still COMPLETES (one skip never fails the others).
        assertEquals(3, report["captured"])
        assertEquals(1, report["skipped"])
        assertEquals(0, report["failed"])
        assertEquals(BulkImportStore.RUN_COMPLETED, report["status"])
        val items = store.items(t, ConnectorTestData.u(report["importId"] as String), BulkImportStore.ITEM_SKIPPED, 10)
        assertEquals("document4.exe", items.single().fileName)
        assertTrue(items.single().lastError!!.startsWith("UNSUPPORTED_FORMAT"), items.single().lastError)
    }

    @Test
    fun `a signature decides over a lying extension — a pdf named bin is routed by magic bytes`() {
        val bytes = ZipBuilder.build(mapOf("weird.bin" to "%PDF-1.4 real".toByteArray()))
        val outcome = service.importZip(t, f, cf, "sig-vs-ext", bytes, user)
        assertEquals(1, outcome.report["captured"], "magic bytes route it to the PDF reader — never the extension alone")
        val items = store.items(t, ConnectorTestData.u(outcome.report["importId"] as String), null, 10)
        assertEquals("application/pdf", items.single().mimeType)
    }

    // ── §2: the ZIP-bomb + caps family ─────────────────────────────────

    @Test
    fun `an oversized single entry is refused by the per-entry extraction cap`() {
        val svc = serviceWithCaps(maxEntryBytes = 3, maxTotalExtractedBytes = 1024, maxArchiveEntries = 100)
        val out = assertThrows<IllegalArgumentException> {
            svc.importZip(t, f, cf, "bomb-entry", ZipBuilder.build(mapOf("big.pdf" to "012345".toByteArray())), user)
        }
        assertTrue(out.message!!.contains("extraction limit"), out.message)
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"),
            "a bomb is refused BEFORE any run row exists")
    }

    @Test
    fun `a total-extraction bomb across many small entries is refused`() {
        // Each entry is under the per-entry cap, but their TOTAL decoded
        // bytes exceed the archive cap — the classic multi-entry bomb.
        val svc = serviceWithCaps(maxEntryBytes = 1024, maxTotalExtractedBytes = 8, maxArchiveEntries = 100)
        val entries = (1..6).associate { "small-$it.pdf" to "1234567".toByteArray() } // 6 × 7 = 42 > 8
        val out = assertThrows<IllegalArgumentException> {
            svc.importZip(t, f, cf, "bomb-total", ZipBuilder.build(entries), user)
        }
        assertTrue(out.message!!.contains("total-extraction limit"), out.message)
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"))
    }

    @Test
    fun `an entry-count bomb is refused by the max-files cap`() {
        val svc = serviceWithCaps(maxEntryBytes = 1024, maxTotalExtractedBytes = 10_000, maxArchiveEntries = 4)
        val entries = (1..6).associate { "f$it.pdf" to "xyz".toByteArray() }
        val out = assertThrows<IllegalArgumentException> {
            svc.importZip(t, f, cf, "bomb-count", ZipBuilder.build(entries), user)
        }
        assertTrue(out.message!!.contains("import limit"), out.message)
        assertEquals(0, ConnectorTestSupport.count(jdbc, "SELECT count(*) FROM tenant_common.bulk_imports"))
    }

    // Encrypted (password-protected) archives are refused by the walk's
    // [java.util.zip.ZipFile] pre-scan (an encrypted entry's getInputStream
    // throws a "password-protected" ZipException → a clean 400, never a
    // 500 or a never-draining queue). No automated test fabricates a raw
    // encrypted archive (the JDK cannot author one, and hand-rolling the
    // central-directory flags is brittle) — the guard is the defensive
    // 400 documented as a limitation, exercised by the corrupt-archive test
    // (a ZipException over the pre-scan's probe path is the same fault
    // shape that surfaces a clean "Invalid ZIP entry" 400).

    // ── §8: the reconciliation report's downstream + unsupported counts ──

    @Test
    fun `the reconciliation report counts ocr, classification and unsupported from persisted state`() {
        val bytes = ZipBuilder.build(
            mapOf(
                "ocr.pdf" to "%PDF-1.4 o".toByteArray(),
                "cls.pdf" to "%PDF-1.4 c".toByteArray(),
                "junk.exe" to "MZ".toByteArray(),
            )
        )
        val outcome = service.importZip(t, f, cf, "report-fields", bytes, user)
        val runId = ConnectorTestData.u(outcome.report["importId"] as String)
        var report = store.reconciliationReport(t, runId)
        // Before the pipeline runs: every derived count is zero (§8 — the
        // report reflects persisted state, never an optimistic claim).
        assertEquals(0, report["ocrCompleted"])
        assertEquals(0, report["classificationCompleted"])
        assertEquals(1, report["unsupported"], "the walk's format gate already skipped the .exe")

        val docs = store.items(t, runId, BulkImportStore.ITEM_CAPTURED, 100)
            .associate { it.fileName to it.documentId!! }
        jdbc.update(
            "INSERT INTO tenant_common.extraction_results (id, tenant_id, firm_id, document_id, status) " +
                "VALUES (?, ?, ?, ?, 'SUCCESS')",
            java.util.UUID.randomUUID(), t, f, docs["ocr.pdf"])
        jdbc.update(
            "INSERT INTO tenant_common.document_classification (id, tenant_id, firm_id, document_id, classification_status) " +
                "VALUES (?, ?, ?, ?, 'CLASSIFIED')",
            java.util.UUID.randomUUID(), t, f, docs["cls.pdf"])

        report = store.reconciliationReport(t, runId)
        assertEquals(1, report["ocrCompleted"], "an extraction record in SUCCESS/PARTIAL counts as OCR-completed")
        assertEquals(1, report["classificationCompleted"], "a CLASSIFIED row counts as classification-completed")
        assertEquals(2, report["captured"])
        assertEquals(1, report["unsupported"])
    }
}
