package com.haawks.capture

import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.domain.ProcessingStatus
import com.haawks.capture.support.FakeDocumentStorage
import com.haawks.capture.support.TestData
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant

/**
 * Controlled transient-storage retry path — closes the "Retries" partial
 * gap from the 2026-12-08 live run, where the requeue + drain re-drive was
 * verified by code audit but a real transient storage failure was never
 * forced (PHASE_2_TODO item "Consumer transient-storage retry (live)"):
 *
 *  1. a capture event is accepted and claimed; the first Wasabi fetch
 *     fails transiently (simulated by [FakeDocumentStorage.setTransientFailures])
 *     → the job is RETRYABLE: `STORAGE_FETCH_FAILED` recorded, re-queued
 *     (`requeueForRetry`: PROCESSING → QUEUED, retries 0 → 1),
 *  2. the scheduled-drain analogue ([CaptureJobDrainRunner.runOnce])
 *     re-claims the re-queued job and re-runs the per-tenant processing
 *     path,
 *  3. the fetch now succeeds → the job reaches terminal PROCESSED with
 *     the verified sha256, the accumulated retry count preserved, and no
 *     second job row (the UNIQUE(tenant, event) dedupe held across the
 *     whole cycle).
 *
 * H2 + fake storage, no broker: this is the controlled stand-in for a
 * transient Wasabi outage — the fetch failure IS a real
 * [com.haawks.capture.storage.DocumentFetchException] through the same
 * catch that a live storage blip would take.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class TransientStorageRetryDrainTest {

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var store: ProcessingJobStore
    @Autowired private lateinit var storage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val drain by lazy {
        // The scheduled runner, exercised one tick at a time (the same
        // construction the D-017 drain integration test uses).
        CaptureJobDrainRunner(
            store, service,
            DocumentProcessingProperties(drainEnabled = true, drainBatchSize = 10)
        )
    }

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.files")
        storage.reset()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        storage.reset()
    }

    private fun job(eventId: String): com.haawks.capture.store.ProcessingJob? {
        TenantContext.set(TestData.TENANT)
        return try {
            store.byTenantAndEvent(TestData.TENANT, eventId)
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `a transient storage fetch failure requeues and the drain re-drives the job to PROCESSED`() {
        val bytes = "resilient-after-outage.pdf".toByteArray()
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key) " +
                "VALUES (?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY
        )
        storage.setResult(TestData.STORAGE_KEY, bytes)
        // The FIRST fetch of the key throws a retryable DocumentFetchException
        // (a transient storage outage); the next fetch serves the bytes.
        storage.setTransientFailures(TestData.STORAGE_KEY, 1)

        // ── 1) First pass: accept + claim + process → transient failure ──
        assertTrue(
            service.handle(
                com.haawks.capture.event.DocumentCapturedEvent(
                    eventId = "ev-transient-retry",
                    eventType = com.haawks.capture.event.DocumentCapturedEvent.EVENT_TYPE,
                    tenantId = TestData.TENANT,
                    firmId = TestData.FIRM,
                    documentId = TestData.DOC,
                    clientFileId = TestData.CLIENT_FILE,
                    occurredAt = Instant.now()
                )
            ),
            "the first delivery is a fresh insert"
        )

        // The transient fetch failure classified the job RETRYABLE: re-queued
        // (not terminal FAILED), retry count bumped, reason recorded.
        val requeued = job("ev-transient-retry")!!
        assertEquals(ProcessingStatus.QUEUED, requeued.status, "a transient failure re-queues, it does not fail terminal")
        assertEquals(1, requeued.retries, "one re-queued attempt is counted on the job")
        assertTrue(
            requeued.lastError!!.startsWith("STORAGE_FETCH_FAILED"),
            "the retryable reason is recorded: ${requeued.lastError}"
        )
        assertNull(requeued.startedAt, "the re-queue clears started_at so the next claim re-stamps it")
        assertNotNull(
            requeued.nextRetryAt,
            "V9: the re-queue stamps a backoff delay (next_retry_at) — the retry is scheduled, not immediate"
        )
        assertEquals(1, storage.fetchCalls.get(), "exactly one (failed) fetch so far")

        // ── 2) The drain re-drives the re-queued job ─────────────────────
        // V9: the re-queued attempt is held by its backoff (next_retry_at in
        // the future) until the delay elapses. In production the drain tick
        // fires every drain-poll-millis and skips not-yet-due jobs; here we
        // simulate the elapsed delay, then the drain claims it.
        val beforeBackoff = drain.runOnce()
        assertEquals(0, beforeBackoff, "a job inside its backoff window is not yet drain-claimable")
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs SET next_retry_at = NULL " +
                "WHERE event_id = ?",
            "ev-transient-retry"
        )
        val reDriven = drain.runOnce()
        assertEquals(1, reDriven, "once the backoff elapses the drain tick re-claims the re-queued job")
        assertNull(TenantContext.tenantId(), "the drain leaves no stale tenant on its thread")

        // ── 3) The re-drive succeeds: terminal PROCESSED ─────────────────
        val finished = job("ev-transient-retry")!!
        assertEquals(ProcessingStatus.PROCESSED, finished.status)
        assertEquals(FakeDocumentStorage.sha256Hex(bytes), finished.verifiedSha256)
        assertEquals(1, finished.retries, "the accumulated retry count is preserved onto the terminal row")
        assertEquals(2, storage.fetchCalls.get(), "one failed + one successful fetch, total")

        // Dedupe held across the whole cycle: still exactly one job row.
        val count = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_processing_jobs WHERE event_id = ?",
            "ev-transient-retry"
        )["n"] as Number).toInt()
        assertEquals(1, count)

        // Terminal: the drain must never re-claim a PROCESSED job.
        assertEquals(0, drain.runOnce(), "a terminal PROCESSED job is never re-driven")
    }
}
