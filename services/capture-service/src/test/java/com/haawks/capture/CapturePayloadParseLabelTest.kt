package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.haawks.capture.MalformedPayloadService.Reason
import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.ocr.OcrExtractionStep
import com.haawks.capture.storage.DocumentStorage
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.capture.support.TestData
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * F-4 — the DLQ reason label must be PRECISE per the observed 2026-12-08
 * deviation (T6b): a valid-JSON payload with a required key absent was
 * labelled `parse_failed` (Jackson threw on the missing non-nullable key),
 * not `missing_required_keys`. The consumer now structure-checks the
 * payload BEFORE the deserialiser ([DocumentCaptureProcessingService.parse]),
 * so this pins the label contract:
 *
 *  - unparseable text / JSON that is not an event object → PARSE_FAILED
 *  - a JSON object with a required key absent / null / blank →
 *    MISSING_REQUIRED_KEYS
 *  - a structurally-complete event → proceeds to the pipeline; the DLQ
 *    handler is never touched
 *
 * No broker, no DB: [MalformedPayloadService] is mocked and the exact
 * reason it receives is what is asserted.
 */
class CapturePayloadParseLabelTest {

    // Relaxed throughout: only the EXACT [MalformedPayloadService.handle]
    // reason tag is asserted; everything else (inserts, claims) is a no-op.
    private val store = mockk<ProcessingJobStore>(relaxed = true)
    private val storage = mockk<DocumentStorage>(relaxed = true)
    private val ocr = mockk<OcrExtractionStep>(relaxed = true)
    private val ocrCompleted = mockk<OcrCompletedPublisher>(relaxed = true)
    private val malformed = mockk<MalformedPayloadService>(relaxed = true)

    /** Mirrors the app's JacksonConfig mapper (KotlinModule + JavaTimeModule
     *  — the shared event's optional Instants deserialise from epoch-seconds). */
    private val mapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .registerModule(JavaTimeModule())

    private val service = DocumentCaptureProcessingService(
        store, storage, DocumentProcessingProperties(), mapper, ocr, ocrCompleted, malformed
    )

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun onTopic(payload: String) =
        service.onDocumentCaptured(payload, "haawks.documents.captured", 0, 17L)

    private fun assertDlqReason(payload: String, reason: Reason) {
        onTopic(payload)
        verify(exactly = 1) {
            malformed.handle(
                "haawks.documents.captured", 0, 17L, payload, reason,
                DocumentProcessingProperties().dlqEnabled
            )
        }
    }

    // ── PARSE_FAILED: not a usable event shape ─────────────────────────────

    @Test
    fun `garbage text is labelled PARSE_FAILED`() {
        assertDlqReason("this is not json at all", Reason.PARSE_FAILED)
    }

    @Test
    fun `a JSON literal null is labelled PARSE_FAILED`() {
        assertDlqReason("null", Reason.PARSE_FAILED)
    }

    @Test
    fun `a JSON array is labelled PARSE_FAILED (the event shape is a JSON object)`() {
        assertDlqReason("[1,2,3]", Reason.PARSE_FAILED)
    }

    // ── MISSING_REQUIRED_KEYS: object shape, required key unusable ─────────

    @Test
    fun `a valid-JSON payload with every required key absent is labelled MISSING_REQUIRED_KEYS`() {
        // The exact T6b shape observed on the live wire (offset 17, 2026-12-08):
        // valid JSON, only optional fields present — pre-fix this was
        // mislabelled PARSE_FAILED because Jackson threw on the missing
        // non-nullable keys.
        assertDlqReason(
            """{"eventType":"DOCUMENT_CAPTURED","occurredAt":1796724083.978}""",
            Reason.MISSING_REQUIRED_KEYS
        )
    }

    @Test
    fun `a JSON null required key is labelled MISSING_REQUIRED_KEYS`() {
        assertDlqReason(
            """{"eventId":"${TestData.DOC}","tenantId":null,"firmId":"${TestData.FIRM}","documentId":"${TestData.DOC}"}""",
            Reason.MISSING_REQUIRED_KEYS
        )
    }

    @Test
    fun `a blank required key is labelled MISSING_REQUIRED_KEYS`() {
        assertDlqReason(
            """{"eventId":"   ","tenantId":"${TestData.TENANT}","firmId":"${TestData.FIRM}","documentId":"${TestData.DOC}"}""",
            Reason.MISSING_REQUIRED_KEYS
        )
    }

    // ── well-formed: no DLQ, the pipeline proceeds ─────────────────────────

    @Test
    fun `a complete event bypasses the DLQ handler and reaches the pipeline`() {
        // A Duplicate insert keeps the test to the parse + accept half
        // (no claim, no fetch, no OCR).
        every {
            store.insertIfAbsent(any(), any(), any(), any(), any(), any(), any())
        } returns ProcessingJobStore.AcceptOutcome.Duplicate

        onTopic(
            """{"eventId":"ev-f4-ok","eventType":"DOCUMENT_CAPTURED","tenantId":"${TestData.TENANT}","firmId":"${TestData.FIRM}","documentId":"${TestData.DOC}"}"""
        )

        verify(exactly = 1) {
            store.insertIfAbsent("ev-f4-ok", TestData.TENANT, TestData.FIRM, TestData.DOC, null, any(), null)
        }
        verify(exactly = 0) {
            malformed.handle(any(), any(), any(), any(), any(), any())
        }
    }
}
