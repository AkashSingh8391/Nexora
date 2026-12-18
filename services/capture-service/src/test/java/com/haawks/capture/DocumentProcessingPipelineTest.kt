package com.haawks.capture

import com.haawks.capture.domain.ProcessingStatus
import com.haawks.capture.event.DocumentCapturedEvent
import com.haawks.capture.support.FakeDocumentStorage
import com.haawks.capture.support.TestData
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The full pipeline against a real (H2) database + a fake Wasabi:
 *  - Successful processing          (QUEUED → PROCESSING → PROCESSED, verified sha)
 *  - Duplicate event handling       (one job row, one fetch, duplicate no-op)
 *  - Wasabi file retrieval          (the object's storage key is what's fetched)
 *  - Missing / inaccessible docs    (no row / soft-deleted / no object → terminal)
 *  - Retry mechanism                (transient storage errors re-queue + succeed)
 *  - Maximum retry attempts         (permanent errors exhaust maxRetries → FAILED)
 *  - Concurrent processing         (8 racers on one event: one fetch, one job)
 *  - Tenant & firm isolation       (cross-tenant / cross-firm events fail closed)
 *
 * Runs the `test` profile: H2 DataSource (PostgreSQL mode, schema-h2.sql),
 * [FakeDocumentStorage] as the `@Primary` DocumentStorage, Flyway off. No
 * Kafka here — [DocumentCapturedConsumerTest] covers the broker path.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class DocumentProcessingPipelineTest {

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var store: ProcessingJobStore
    @Autowired private lateinit var storage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate

    // ── fixtures ────────────────────────────────────────────────────────────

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

    private fun event(
        eventId: String,
        documentId: String = TestData.DOC,
        tenantId: String = TestData.TENANT,
        firmId: String = TestData.FIRM,
        sha256: String? = null
    ) = DocumentCapturedEvent(
        eventId = eventId,
        eventType = DocumentCapturedEvent.EVENT_TYPE,
        tenantId = tenantId,
        firmId = firmId,
        documentId = documentId,
        clientFileId = TestData.CLIENT_FILE,
        sha256 = sha256,
        occurredAt = Instant.now()
    )

    private fun fileRow(documentId: String, tenant: String, firm: String, storageKey: String, deleted: Boolean = false) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, deleted_at) " +
                "VALUES (?,?,?,?,?,?)",
            documentId, tenant, firm, TestData.CLIENT_FILE, storageKey,
            if (deleted) java.sql.Timestamp.from(Instant.now()) else null
        )
    }

    /** The ordered attempt history (V9), read under the acting tenant. */
    private fun attempts(eventId: String): List<com.haawks.capture.store.ProcessingJobAttempt> {
        TenantContext.set(TestData.TENANT)
        return try {
            store.attemptsForEvent(eventId)
        } finally {
            TenantContext.clear()
        }
    }

    private fun jobRow(eventId: String, tenant: String = TestData.TENANT): com.haawks.capture.store.ProcessingJob? {
        TenantContext.set(tenant)
        return try {
            store.byTenantAndEvent(tenant, eventId)
        } finally {
            TenantContext.clear()
        }
    }

    /**
     * V9 backoff: a re-queued attempt is held by its `next_retry_at` delay.
     * Simulating the wait (a real backoff is seconds-to-minutes, not
     * test-friendly) clears the gate so the drain re-drives the job —
     * equivalent to the delay having elapsed in production.
     */
    private fun advanceBackoff(eventId: String) {
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs SET next_retry_at = NULL WHERE event_id = ?",
            eventId
        )
    }

    /** One drain tick: claim the next QUEUED job for the firm (or null). */
    private fun drainOnce(firm: String = TestData.FIRM): com.haawks.capture.store.ProcessingJob? {
        TenantContext.set(TestData.TENANT, firm)
        return try {
            store.claimNextQueuedJob(firm)
        } finally {
            TenantContext.clear()
        }
    }

    private fun insertQueued(eventId: String, firm: String = TestData.FIRM) {
        TenantContext.set(TestData.TENANT, firm)
        try {
            store.insertIfAbsent(eventId, TestData.TENANT, firm, TestData.DOC, TestData.CLIENT_FILE, Instant.now())
        } finally {
            TenantContext.clear()
        }
    }

    // ── 1. Successful processing ───────────────────────────────────────────

    @Test
    fun `successful processing advances QUEUED to PROCESSING to PROCESSED and records the verified hash`() {
        val bytes = "contract-v1.pdf".toByteArray()
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, bytes)

        assertTrue(service.handle(event("ev-ok-1")))

        val j = jobRow("ev-ok-1")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)
        assertEquals(FakeDocumentStorage.sha256Hex(bytes), j.verifiedSha256)
        assertEquals(0, j.retries)
        assertNull(j.lastError)
        assertNotNull(j.startedAt)
        assertNotNull(j.finishedAt)
    }

    @Test
    fun `capture-time sha256 in the event is cross-checked against the fetched object`() {
        val bytes = "audit-report.pdf".toByteArray()
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, bytes)

        service.handle(event("ev-sha-ok", sha256 = FakeDocumentStorage.sha256Hex(bytes)))

        val j = jobRow("ev-sha-ok")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)
        assertEquals(FakeDocumentStorage.sha256Hex(bytes), j.verifiedSha256)
    }

    @Test
    fun `sha mismatch between the event and the stored object is terminal`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, "real-bytes".toByteArray())

        service.handle(event("ev-sha-bad", sha256 = TestData.FAKE_SHA))

        val j = jobRow("ev-sha-bad")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("SHA256_MISMATCH"))
        // Terminal: the drain path must never re-claim it.
        assertNull(drainOnce())
    }

    // ── 2. Duplicate event handling ─────────────────────────────────────────

    @Test
    fun `a replayed event creates exactly one job and triggers exactly one fetch`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, "once".toByteArray())

        val ev = event("ev-dup")
        assertTrue(service.handle(ev), "first delivery is a fresh insert")
        assertFalse(service.handle(ev), "replay of the same eventId is a no-op")
        assertFalse(service.handle(ev), "and so is the third delivery")

        val j = jobRow("ev-dup")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)
        assertEquals(1, storage.fetchCalls.get(), "the object is fetched exactly once")
        assertEquals(1, jobCount("ev-dup"))
    }

    private fun jobCount(eventId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_processing_jobs WHERE event_id = ?",
            eventId
        )["n"] as Number).toInt()

    // ── 3. Wasabi file retrieval ────────────────────────────────────────────

    @Test
    fun `the object retrieved is the one named by the files row storage key, not the event`() {
        val bytes = "drive-bytes".toByteArray()
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, bytes)

        service.handle(event("ev-retrieval"))

        assertEquals(listOf(TestData.STORAGE_KEY), storage.fetchLog.toList())
        val j = jobRow("ev-retrieval")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)
    }

    // ── 4. Missing or inaccessible documents ────────────────────────────────

    @Test
    fun `a document with no files row fails terminal without touching storage`() {
        storage.setResult(TestData.STORAGE_KEY, "x".toByteArray())

        service.handle(event("ev-no-row"))

        val j = jobRow("ev-no-row")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM"))
        assertEquals(0, storage.fetchCalls.get(), "storage must not be probed for a row that does not exist")
    }

    @Test
    fun `a soft-deleted document is treated as inaccessible`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY, deleted = true)
        storage.setResult(TestData.STORAGE_KEY, "x".toByteArray())

        service.handle(event("ev-deleted"))

        val j = jobRow("ev-deleted")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM"))
        assertEquals(0, storage.fetchCalls.get())
    }

    @Test
    fun `a storage object that is missing fails terminal (no retry loop)`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, null) // 404

        service.handle(event("ev-missing-obj"))

        val j = jobRow("ev-missing-obj")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_MISSING_IN_STORAGE"))
        assertEquals(1, storage.fetchCalls.get(), "the 404 is terminal: exactly one fetch, no re-queue")
        assertNull(drainOnce())
    }

    // ── 5. Retry mechanism ───────────────────────────────────────────────────

    @Test
    fun `transient storage errors are re-queued and eventually succeed`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        val bytes = "resilient".toByteArray()
        storage.setResult(TestData.STORAGE_KEY, bytes)
        storage.setTransientFailures(TestData.STORAGE_KEY, 2) // fail, fail, then the bytes
        insertQueued("ev-retry")

        var claimed = drainOnce()
        var attempts = 0
        while (claimed != null) {
            attempts++
            service.processJob(claimed)
            advanceBackoff("ev-retry") // V9: simulate the retry delay having elapsed
            claimed = drainOnce()
        }

        assertEquals(3, attempts, "two transient failures then one success")
        assertEquals(3, storage.fetchCalls.get())
        val j = jobRow("ev-retry")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)
        assertEquals(2, j.retries, "the two re-queued attempts are counted on the job")
        assertEquals(FakeDocumentStorage.sha256Hex(bytes), j.verifiedSha256)
    }

    @Test
    fun `a re-queued job is held by its backoff delay until it elapses`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        val bytes = "backoff".toByteArray()
        storage.setResult(TestData.STORAGE_KEY, bytes)
        storage.setTransientFailures(TestData.STORAGE_KEY, 1) // fail once, then serve
        insertQueued("ev-backoff")

        // First claim: transient failure → re-queued WITH a future next_retry_at.
        val claimed = drainOnce()!!
        service.processJob(claimed)
        val requeued = jobRow("ev-backoff")!!
        assertEquals(ProcessingStatus.QUEUED, requeued.status)
        assertEquals(1, requeued.retries)
        assertNotNull(requeued.nextRetryAt, "a re-queued retry stamps its backoff eligibility")

        // While the backoff has not elapsed: the drain finds nothing to claim —
        // no hot re-processing loop against a transient outage.
        assertNull(drainOnce(), "a job inside its backoff window is not claimable")

        // The attempt history records the RETRY attempt with the reason.
        val attempts = attempts("ev-backoff")
        assertTrue(attempts.any { it.outcome == "RETRY" && it.reason?.contains("STORAGE_FETCH_FAILED") == true },
            "the retry attempt is recorded in the ordered history")

        // The delay elapses → the drain re-drives, the fetch now succeeds.
        advanceBackoff("ev-backoff")
        val second = drainOnce()
        assertNotNull(second, "a job whose backoff has elapsed is claimable again")
        service.processJob(second!!)
        assertEquals(ProcessingStatus.PROCESSED, jobRow("ev-backoff")!!.status)
    }

    @Test
    fun `a re-queued job records every attempt in the ordered history`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, "history".toByteArray())
        storage.setTransientFailures(TestData.STORAGE_KEY, 2) // two failures, then success
        insertQueued("ev-history")

        var claimed = drainOnce()
        while (claimed != null) {
            service.processJob(claimed)
            advanceBackoff("ev-history")
            claimed = drainOnce()
        }

        val history = attempts("ev-history")
        assertEquals(
            listOf("RETRY", "RETRY", "PROCESSED"),
            history.map { it.outcome },
            "two transient failures + the success are the ordered attempts"
        )
        assertEquals(
            listOf(1, 2, 3),
            history.map { it.attemptNumber },
            "attempt numbers are sequential"
        )
        assertEquals(ProcessingStatus.PROCESSED, jobRow("ev-history")!!.status)
    }

    // ── 6. Maximum retry attempts ───────────────────────────────────────────

    @Test
    fun `a permanent storage error exhausts the retry budget and fails terminal`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setFail(TestData.STORAGE_KEY) // retryable, never recovers
        insertQueued("ev-exhaust")

        var claimed = drainOnce()
        var attempts = 0
        while (claimed != null) {
            attempts++
            service.processJob(claimed)
            advanceBackoff("ev-exhaust") // V9: the delay elapses between claims
            claimed = drainOnce()
        }

        val j = jobRow("ev-exhaust")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        // maxRetries = 3 (DocumentProcessingProperties default): the job fails
        // terminal once it has retried 3 times — the 4th claim finds retries=3.
        assertEquals(3, j.retries)
        assertTrue(j.lastError!!.contains("max retries (3) exhausted"))
        assertEquals(4, attempts, "3 re-queues + the terminal attempt")
        assertEquals(4, storage.fetchCalls.get())
        assertNull(drainOnce(), "a terminal FAILED job is never drained again")
        // A permanent failure is terminal, immediate: no backoff holds it.
        assertNull(j.nextRetryAt, "a terminal FAILED job has no retry delay")
        val history = attempts("ev-exhaust")
        assertEquals(listOf("RETRY", "RETRY", "RETRY", "FAILED"), history.map { it.outcome },
            "the attempt trail shows three re-queues then the terminal failure")
    }

    @Test
    fun `an oversized document is terminal and never retried`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setTooLarge(TestData.STORAGE_KEY)
        insertQueued("ev-too-big")

        service.processJob(drainOnce()!!)

        val j = jobRow("ev-too-big")!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_TOO_LARGE"))
        assertEquals(0, j.retries, "a size overflow is not retryable — no attempts counted")
        assertNull(drainOnce())
    }

    // ── 7. Concurrent processing ────────────────────────────────────────────

    @Test
    fun `eight workers racing on one event process it exactly once`() {
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, "raced".toByteArray())

        val racers = 8
        val executor = Executors.newFixedThreadPool(racers)
        val results = CopyOnWriteArrayList<Boolean>()
        val startGate = java.util.concurrent.CyclicBarrier(racers)
        val latch = CountDownLatch(racers)
        repeat(racers) {
            executor.execute {
                startGate.await() // all eight hit the insert at the same instant
                val fresh = service.handle(event("ev-race"))
                results.add(fresh)
                latch.countDown()
            }
        }
        assertTrue(latch.await(30, TimeUnit.SECONDS))
        executor.shutdown()

        assertEquals(1, results.count { it }, "exactly one racer won the insert")
        assertEquals(racers - 1, results.count { !it })
        assertEquals(1, jobCount("ev-race"))
        val j = jobRow("ev-race")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status)
        assertEquals(1, storage.fetchCalls.get(), "the race serialises on the claim: one fetch")
    }

    // ── 8. Tenant & firm isolation ──────────────────────────────────────────

    @Test
    fun `an event from another tenant can only read that tenant's documents`() {
        // The document belongs to TENANT/FIRM; the event claims OTHER_TENANT.
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, "leak".toByteArray())

        service.handle(event("ev-x-tenant", tenantId = TestData.OTHER_TENANT))

        val j = jobRow("ev-x-tenant", TestData.OTHER_TENANT)!!
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM"))
        assertEquals(0, storage.fetchCalls.get(), "no cross-tenant storage probe")

        // And the tenant's own queue is untouched by the foreign job:
        assertNull(drainOnce(TestData.FIRM))
    }

    @Test
    fun `the store refuses to insert a job for a tenant that is not the bound one`() {
        // boundTenant(TENANT) != event tenant(OTHER_TENANT) → fail closed.
        assertThrows(IllegalArgumentException::class.java) {
            TenantContext.set(TestData.TENANT, TestData.FIRM)
            try {
                store.insertIfAbsent(
                    "ev-mix", TestData.OTHER_TENANT, TestData.FIRM, TestData.DOC,
                    TestData.CLIENT_FILE, Instant.now()
                )
            } finally {
                TenantContext.clear()
            }
        }
        assertNull(jobRow("ev-mix", TestData.TENANT))
        assertNull(jobRow("ev-mix", TestData.OTHER_TENANT))
    }

    @Test
    fun `findDocument is firm-scoped so another firms copy of the same document is invisible`() {
        // Same tenant, two firms: the document row lives under FIRM only.
        fileRow(TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.STORAGE_KEY)
        storage.setResult(TestData.STORAGE_KEY, "x".toByteArray())

        // The event targets OTHER_FIRM with the same documentId → the scoped
        // (tenant, firm) lookup finds nothing → terminal, no fetch.
        service.handle(event("ev-x-firm", firmId = TestData.OTHER_FIRM))

        val j = jobRow("ev-x-firm")!!
        assertEquals(TestData.OTHER_FIRM, j.firmId)
        assertEquals(ProcessingStatus.FAILED, j.status)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM"))
        assertEquals(0, storage.fetchCalls.get())

        // Firm-scoped drain: the FIRM worker's queue must not contain the
        // OTHER_FIRM job and vice versa.
        assertNull(drainOnce(TestData.OTHER_FIRM), "its only job is already terminal")
    }

    @Test
    fun `queued jobs are isolated by firm on the drain path`() {
        insertQueued("ev-q-other", firm = TestData.OTHER_FIRM)
        insertQueued("ev-q-firm", firm = TestData.FIRM)

        val claimed = drainOnce(TestData.FIRM)
        assertEquals("ev-q-firm", claimed?.eventId)
        assertEquals("ev-q-other", drainOnce(TestData.OTHER_FIRM)?.eventId)
    }

    // ── 9. Job store: tenant read scoping (direct, no service layer) ────────

    @Test
    fun `a job is only readable under its own tenant`() {
        insertQueued("ev-scope")

        TenantContext.set(TestData.TENANT)
        val own = try { store.byTenantAndEvent(TestData.TENANT, "ev-scope") } finally { TenantContext.clear() }
        assertNotNull(own, "the owning tenant's session reads its own job")

        // A session bound to ANOTHER tenant simply cannot see the job: the
        // read is tenant-scoped by the WHERE clause (RLS enforces the same on
        // PostgreSQL), so it returns nothing — fail closed, no leak.
        TenantContext.set(TestData.OTHER_TENANT)
        val foreign = try { store.byTenantAndEvent(TestData.OTHER_TENANT, "ev-scope") } finally { TenantContext.clear() }
        assertNull(foreign, "the WHERE-clause scoping hides the job from another tenant's session")
    }

    @Test
    fun `an unbound tenant context refuses store access (fail closed)`() {
        TenantContext.clear()
        assertThrows(IllegalArgumentException::class.java) {
            store.byTenantAndEvent(TestData.TENANT, "anything")
        }
        TenantContext.set(null)
        assertThrows(IllegalArgumentException::class.java) {
            store.byTenantAndEvent(TestData.TENANT, "anything")
        }.also { TenantContext.clear() }
    }
}
