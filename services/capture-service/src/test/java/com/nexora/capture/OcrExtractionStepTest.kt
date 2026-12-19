package com.nexora.capture

import com.nexora.capture.config.OcrProperties
import com.nexora.capture.ocr.OcrClient
import com.nexora.capture.ocr.OcrExtractionStep
import com.nexora.capture.store.ExtractionResultStore
import com.nexora.capture.support.TestData
import com.nexora.capture.store.ProcessingJob
import com.nexora.capture.domain.ProcessingStatus
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [OcrExtractionStep] — the decision logic between the pipeline and the
 * Python OCR toolchain (the toolchain itself is exercised by the Python
 * test suite + Docker image, not here):
 *
 *  - OCR disabled → Skipped (the job stays on the retrieval contract)
 *  - idempotency: a job whose result is already stored never re-runs OCR
 *  - toolchain transiently unavailable → Unavailable (re-queueable)
 *  - FAILED extraction of a valid document → Terminal
 *  - SUCCESS / PARTIAL extraction → Stored
 */
class OcrExtractionStepTest {

    @Test
    fun `JSON reports use native extraction and reject malformed content`() {
        val client = OcrClient(OcrProperties(enabled = true))
        fun parse(body: String) = client.extract("report", "BalanceSheet.JSON", body.toByteArray())!!.output
        val body = """{"Reports":[{"ReportName":"Balance Sheet"}]}"""
        assertEquals(body, parse(body).combinedText)
        assertEquals("FAILED", parse(body + "{}").status)
        assertEquals("FAILED", parse("broken").status)
    }

    private val ocrClient: OcrClient = mockk(relaxed = true)
    private val store: ExtractionResultStore = mockk(relaxed = true)
    private val step: OcrExtractionStep =
        OcrExtractionStep(ocrClient, store, OcrProperties(enabled = true))

    private val job = ProcessingJob(
        eventId = "ev-ocr-step",
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = TestData.DOC,
        clientFileId = TestData.CLIENT_FILE,
        status = ProcessingStatus.PROCESSING,
        retries = 0,
        lastError = null,
        enqueuedAt = Instant.now(),
        startedAt = Instant.now(),
        finishedAt = null
    )

    private val output: OcrClient.OcrOutput = OcrClient.OcrOutput(
        documentId = TestData.DOC,
        fileName = "report.pdf",
        fileType = "pdf",
        status = "SUCCESS",
        totalPages = 10,
        pagesJson = "[]",
        combinedText = "text",
        methodCountsJson = "{}",
        fallbackPages = 0,
        failedPages = 0,
        avgConfidence = 0.9,
        errors = null,
        elapsedMs = 100L
    )

    // ── OCR disabled: the pipeline keeps its retrieval contract ──────────

    @Test
    fun `ocr disabled means the step is a no-op and the client is never touched`() {
        val disabledStep = OcrExtractionStep(ocrClient, store, OcrProperties(enabled = false))
        val outcome = disabledStep.run(job, "report.pdf", "bytes".toByteArray())
        assertIs<OcrExtractionStep.Outcome.Skipped>(outcome)
        verify(exactly = 0) { ocrClient.extract(any(), any(), any()) }
        verify(exactly = 0) { store.store(any(), any()) }
    }

    // ── Idempotency: an already-stored result is never re-extracted ───────

    @Test
    fun `a job with an existing result returns Stored without re-running OCR`() {
        val stored = ExtractionResultStore.ExtractionRow(
            id = "row-idem",
            eventId = job.eventId,
            tenantId = TestData.TENANT,
            firmId = TestData.FIRM,
            documentId = TestData.DOC,
            status = "SUCCESS",
            fileType = "pdf",
            totalPages = 10,
            failedPages = 0,
            fallbackPages = 0,
            avgConfidence = 0.9,
            pagesJson = "[]",
            combinedText = "text",
            methodCountsJson = "{}",
            elapsedMs = 100L,
            lastError = null
        )
        every { store.existsForEvent(job.eventId) } returns true
        every { store.byEvent(job.eventId) } returns stored

        val outcome = step.run(job, "report.pdf", "bytes".toByteArray())
        assertIs<OcrExtractionStep.Outcome.Stored>(outcome)
        verify(exactly = 0) { ocrClient.extract(any(), any(), any()) }
        verify(exactly = 0) { store.store(any(), any()) }
    }

    // ── Unavailable toolchain → retryable ──────────────────────────────────

    @Test
    fun `a missing OCR toolchain is reported Unavailable (re-queueable)`() {
        every { store.existsForEvent(job.eventId) } returns false
        every { ocrClient.extract(TestData.DOC, "report.pdf", any()) } returns null

        val outcome = step.run(job, "report.pdf", "bytes".toByteArray())
        assertIs<OcrExtractionStep.Outcome.Unavailable>(outcome)
        verify(exactly = 0) { store.store(any(), any()) }
    }

    // ── FAILED extraction of a valid document → terminal ──────────────────

    @Test
    fun `a FAILED extraction is terminal (no retry loop will ever succeed)`() {
        val failedOutput = output.copy(status = "FAILED", errors = "[\"cannot open PDF\"]")
        every { store.existsForEvent(job.eventId) } returns false
        every { ocrClient.extract(TestData.DOC, "report.pdf", any()) } returns
            OcrClient.Outcome("FAILED", mockk(), failedOutput)
        every { store.store(job.eventId, any()) } returns "row-failed-id"

        val outcome = step.run(job, "report.pdf", "bytes".toByteArray())
        val terminal = assertIs<OcrExtractionStep.Outcome.Terminal>(outcome)
        assertTrue(terminal.reason.startsWith("OCR_FAILED"))
        verify(exactly = 1) { store.store(job.eventId, any()) }
    }

    // ── SUCCESS / PARTIAL → Stored ─────────────────────────────────────────

    @Test
    fun `a SUCCESS extraction is stored and completes the job`() {
        every { store.existsForEvent(job.eventId) } returns false
        every { ocrClient.extract(TestData.DOC, "report.pdf", any()) } returns
            OcrClient.Outcome("SUCCESS", mockk(), output)
        every { store.store(job.eventId, any()) } returns "row-success-id"

        val outcome = step.run(job, "report.pdf", "bytes".toByteArray())
        val stored = assertIs<OcrExtractionStep.Outcome.Stored>(outcome)
        assertEquals("SUCCESS", stored.result.status)
        assertNotNull(stored.result.combinedText)
        assertEquals("row-success-id", stored.storedResultId, "the persisted row id is handed to the P0-2 publisher")
        verify(exactly = 1) { store.store(job.eventId, any()) }
    }

    @Test
    fun `a PARTIAL extraction is stored (not terminal — partial text is still usable)`() {
        val partialOutput = output.copy(status = "PARTIAL", failedPages = 3)
        every { store.existsForEvent(job.eventId) } returns false
        every { ocrClient.extract(TestData.DOC, "report.pdf", any()) } returns
            OcrClient.Outcome("PARTIAL", mockk(), partialOutput)
        every { store.store(job.eventId, any()) } returns "row-partial-id"

        val outcome = step.run(job, "report.pdf", "bytes".toByteArray())
        val stored = assertIs<OcrExtractionStep.Outcome.Stored>(outcome)
        assertEquals("PARTIAL", stored.result.status)
        assertEquals("row-partial-id", stored.storedResultId)
    }
}
