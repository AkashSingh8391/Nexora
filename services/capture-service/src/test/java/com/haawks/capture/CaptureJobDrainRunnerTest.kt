package com.haawks.capture

import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.support.TestData
import com.haawks.capture.store.ProcessingJob
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * D-017 — [CaptureJobDrainRunner] unit tests (MockK; no DB, no scheduler).
 *
 *  - the gate: `drain-enabled` off ⇒ the tick is a no-op (nothing claimed)
 *  - an empty claim ⇒ nothing is processed
 *  - a re-queued job ⇒ re-driven via the per-tenant path, with
 *    [TenantContext] bound to the CLAIMED row's tenant/firm for the
 *    duration of the processing call and cleared afterwards (the scheduler
 *    thread must never carry a stale tenant into the next tick)
 *  - a claim failure ⇒ back-off (logged, no throw out of the tick)
 */
class CaptureJobDrainRunnerTest {

    private val store: ProcessingJobStore = mockk(relaxed = true)
    private val service: DocumentCaptureProcessingService = mockk(relaxed = true)

    private fun runner(drainEnabled: Boolean) = CaptureJobDrainRunner(
        store, service,
        DocumentProcessingProperties(
            drainEnabled = drainEnabled,
            drainPollMillis = 1_000,
            drainBatchSize = 5,
            drainStaleAfterMillis = 300_000
        )
    )

    private val now = java.time.Instant.now()
    private val job = ProcessingJob(
        eventId = "ev-drain-1",
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = TestData.DOC,
        clientFileId = TestData.CLIENT_FILE,
        status = com.haawks.capture.domain.ProcessingStatus.PROCESSING,
        retries = 2,
        lastError = "OCR_UNAVAILABLE: transient",
        enqueuedAt = now,
        startedAt = now,
        finishedAt = null
    )

    @BeforeEach
    fun setUp() {
        TenantContext.clear()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    @Test
    fun `a disabled runner claims nothing and processes nothing`() {
        assertEquals(0, runner(drainEnabled = false).runOnce())
        verify(exactly = 0) { store.drainClaimStaleJobs(any(), any()) }
        verify(exactly = 0) { service.processJob(any()) }
    }

    @Test
    fun `an empty claim processes nothing`() {
        every { store.drainClaimStaleJobs(5, 300_000) } returns emptyList()

        assertEquals(0, runner(drainEnabled = true).runOnce())
        verify(exactly = 0) { service.processJob(any()) }
    }

    @Test
    fun `a requeued job is re-driven under its own tenant context and the context is cleared after`() {
        var seenTenant: String? = "sentinel"
        var seenFirm: String? = "sentinel"
        val processed = mutableListOf<ProcessingJob>()
        every { store.drainClaimStaleJobs(5, 300_000) } returns listOf(job)
        every { service.processJob(any()) } answers {
            seenTenant = TenantContext.tenantId()
            seenFirm = TenantContext.firmId()
            processed += firstArg<ProcessingJob>()
        }

        assertEquals(1, runner(drainEnabled = true).runOnce())

        // The processing call ran WITH the claimed row's tenant/firm bound.
        assertEquals(TestData.TENANT, seenTenant)
        assertEquals(TestData.FIRM, seenFirm)
        // ...and the scheduler thread is left clean (the next tick must
        // never see a stale tenant).
        assertEquals(1, processed.size)
        assertEquals(job, processed.single())
        assertTrue(TenantContext.tenantId() == null, "TenantContext must be cleared after the tick")
        assertTrue(TenantContext.firmId() == null)
    }

    @Test
    fun `a claim failure backs off without throwing out of the tick`() {
        every { store.drainClaimStaleJobs(5, 300_000) } throws RuntimeException("db down")

        assertEquals(0, runner(drainEnabled = true).runOnce())
        verify(exactly = 0) { service.processJob(any()) }
    }
}
