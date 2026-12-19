package com.nexora.capture

import com.nexora.capture.config.DocumentProcessingProperties
import com.nexora.capture.domain.ProcessingStatus
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.store.ProcessingJobStore
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * D-017 — the cross-tenant drain re-drive against a real (H2) database:
 *
 *  - a REQUEUED job (QUEUED, retries>0) a failed worker left behind is
 *    claimed by the tenant-less drain and re-processed to PROCESSED on the
 *    per-tenant path
 *  - a STALE PROCESSING row (worker crashed mid-job, `started_at` older than
 *    the window) is reclaimed the same way
 *  - a HEALTHY in-flight PROCESSING row (started within the stale window) is
 *    NOT touched — the drain never steals a live worker's job
 *
 * H2 has no RLS/GUC layer, so the portable claim branch runs here; the
 * Postgres SECURITY DEFINER branch (V7) is exercised by the opt-in
 * `SMOKE_PG_URL`-gated test and live E2E.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class DrainRunnerIntegrationTest {

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var store: ProcessingJobStore
    @Autowired private lateinit var storage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val runner by lazy {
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

    private fun seedDocument(eventId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, filename) " +
                "VALUES (?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE,
            TestData.STORAGE_KEY, "report.pdf"
        )
        storage.setResult(TestData.STORAGE_KEY, "drained-$eventId".toByteArray())
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            store.insertIfAbsent(eventId, TestData.TENANT, TestData.FIRM, TestData.DOC, TestData.CLIENT_FILE, Instant.now())
        } finally {
            TenantContext.clear()
        }
    }

    /** Simulate `requeueForRetry`'s effect directly (QUEUED, retries>0, error kept). */
    private fun markRequeued(eventId: String, retries: Int, reason: String) {
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs " +
                "SET status = 'QUEUED', retries = ?, last_error = ?, started_at = NULL " +
                "WHERE event_id = ?",
            retries, reason, eventId
        )
    }

    /** Simulate a worker crash: PROCESSING with an old `started_at`.
     *  The timestamp is computed in Kotlin (a parameterized Postgres
     *  `? MINUTE` interval multiply is not portable to H2). */
    private fun markStaleProcessing(eventId: String, staleMinutesAgo: Long) {
        jdbc.update(
            "UPDATE tenant_common.document_processing_jobs " +
                "SET status = 'PROCESSING', started_at = ? WHERE event_id = ?",
            java.sql.Timestamp.from(Instant.now().minus(staleMinutesAgo, ChronoUnit.MINUTES)),
            eventId
        )
    }

    private fun jobStatus(eventId: String): ProcessingStatus? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            store.byTenantAndEvent(TestData.TENANT, eventId)?.status
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `a requeued job is re-claimed cross-tenant and re-processed to PROCESSED`() {
        seedDocument("ev-drain-requeued")
        markRequeued("ev-drain-requeued", retries = 1, reason = "OCR_UNAVAILABLE: transient toolchain blip")
        assertEquals(ProcessingStatus.QUEUED, jobStatus("ev-drain-requeued"))

        val reDriven = runner.runOnce()

        assertEquals(1, reDriven)
        assertEquals(ProcessingStatus.PROCESSED, jobStatus("ev-drain-requeued"))
        assertNull(TenantContext.tenantId(), "the drain leaves no stale tenant on its thread")
    }

    @Test
    fun `a stale PROCESSING row (crashed worker) is reclaimed and finished`() {
        seedDocument("ev-drain-stale")
        markStaleProcessing("ev-drain-stale", staleMinutesAgo = 10) // older than the 5-min window

        val reDriven = runner.runOnce()

        assertEquals(1, reDriven)
        assertEquals(ProcessingStatus.PROCESSED, jobStatus("ev-drain-stale"))
    }

    @Test
    fun `a healthy in-flight PROCESSING row is NOT stolen by the drain`() {
        seedDocument("ev-drain-live")
        markStaleProcessing("ev-drain-live", staleMinutesAgo = 0) // started now — in-flight

        val reDriven = runner.runOnce()

        assertEquals(0, reDriven, "an in-flight job (started within the stale window) must not be re-claimed")
        assertEquals(ProcessingStatus.PROCESSING, jobStatus("ev-drain-live"))
    }
}
