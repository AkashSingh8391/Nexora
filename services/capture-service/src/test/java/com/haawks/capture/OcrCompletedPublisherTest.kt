package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.event.OcrCompletedEvent
import com.haawks.capture.store.ExtractionResultStore.OcrExtractionRecord
import com.haawks.capture.store.ProcessingJob
import com.haawks.capture.domain.ProcessingStatus
import com.haawks.capture.support.TestData
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.kafka.core.KafkaTemplate
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * P0-2 [OcrCompletedPublisher] decision logic (no broker):
 *  - feature off by default → never publishes
 *  - a FAILED extraction result → NEVER announced as completed
 *  - a duplicate store (null row id) → no re-announcement
 *  - a persisted SUCCESS result → one event on `haawks.documents.ocr-completed`,
 *    keyed by the event id, carrying the stored text + provenance + result id
 *  - a Kafka failure is swallowed (soft-fail): the job never fails on a
 *    missed event, and the publisher reports the failure instead of throwing
 */
class OcrCompletedPublisherTest {

    private val kafka: KafkaTemplate<String, String> = mockk(relaxed = true)
    private val mapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .registerModule(JavaTimeModule())

    private val job = ProcessingJob(
        eventId = "ev-pub-1",
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = TestData.DOC,
        clientFileId = TestData.CLIENT_FILE,
        status = ProcessingStatus.PROCESSED,
        retries = 0,
        enqueuedAt = Instant.now(),
        startedAt = Instant.now(),
        finishedAt = Instant.now(),
        expectedSha256 = "sha-expected",
        verifiedSha256 = "sha-verified"
    )

    private fun record(status: String = "SUCCESS") = OcrExtractionRecord(
        documentId = TestData.DOC,
        status = status,
        fileType = "pdf",
        totalPages = 4,
        failedPages = if (status == "PARTIAL") 1 else 0,
        fallbackPages = 0,
        avgConfidence = 0.91,
        pagesJson = "[]",
        combinedText = "Company Name: Wire Co",
        methodCountsJson = """{"NATIVE_PDF":4}""",
        elapsedMs = 120L,
        lastError = null
    )

    private fun props(ocrCompletedPublishEnabled: Boolean) = DocumentProcessingProperties(
        ocrCompletedPublishEnabled = ocrCompletedPublishEnabled
    )

    @Test
    fun `the feature is off by default and nothing is published`() {
        val publisher = OcrCompletedPublisher(kafka, props(false), mapper)
        val sent = publisher.publish(job, record(), "row-id-1")
        assertFalse(sent)
        verify(exactly = 0) { kafka.send(any<String>(), any<String>(), any<String>()) }
    }

    @Test
    fun `a FAILED extraction result is never announced as completed`() {
        val publisher = OcrCompletedPublisher(kafka, props(true), mapper)
        val sent = publisher.publish(job, record(status = "FAILED"), "row-id-failed")
        assertFalse(sent)
        verify(exactly = 0) { kafka.send(any(), any(), any()) }
    }

    @Test
    fun `a duplicate store (null row id) is not re-announced`() {
        val publisher = OcrCompletedPublisher(kafka, props(true), mapper)
        val sent = publisher.publish(job, record(), null)
        assertFalse(sent)
        verify(exactly = 0) { kafka.send(any(), any(), any()) }
    }

    @Test
    fun `a persisted SUCCESS result publishes one event with the stored payload`() {
        val publisher = OcrCompletedPublisher(kafka, props(true), mapper)
        val sent = publisher.publish(job, record(), "row-id-1")
        assertTrue(sent, "the send is issued")

        val topicSlot = slot<String>()
        val keySlot = slot<String>()
        val valueSlot = slot<String>()
        verify(exactly = 1) {
            kafka.send(capture(topicSlot), capture(keySlot), capture(valueSlot))
        }
        assertEquals("haawks.documents.ocr-completed", topicSlot.captured)
        assertEquals("ev-pub-1", keySlot.captured, "keyed by the event id (partition-ordering per occurrence)")

        val event = mapper.readValue(valueSlot.captured, OcrCompletedEvent::class.java)
        assertEquals(OcrCompletedEvent.EVENT_TYPE, event.eventType)
        assertEquals(TestData.TENANT, event.tenantId, "tenant id comes from the job row (trusted server-side)")
        assertEquals(TestData.FIRM, event.firmId)
        assertEquals(TestData.DOC, event.documentId)
        assertEquals("Company Name: Wire Co", event.text, "the STORED combined text goes on the wire")
        assertEquals("row-id-1", event.extractionResultId)
        assertEquals("SUCCESS", event.extractionStatus)
        assertEquals("hybrid-ocr", event.ocr?.provider)
        assertEquals(4, event.ocr?.pages)
        assertEquals(0.91, event.ocr?.confidence!!, 0.0001)
        assertEquals("sha-verified", event.sha256)
        assertEquals("ev-pub-1", event.eventId)
    }

    @Test
    fun `a PARTIAL result IS published (usable text, provenance records the math)`() {
        val publisher = OcrCompletedPublisher(kafka, props(true), mapper)
        val sent = publisher.publish(job, record(status = "PARTIAL"), "row-id-partial")
        assertTrue(sent)
        val valueSlot = slot<String>()
        verify(exactly = 1) { kafka.send(any(), any(), capture(valueSlot)) }
        val event = mapper.readValue(valueSlot.captured, OcrCompletedEvent::class.java)
        assertEquals("PARTIAL", event.extractionStatus)
    }

    @Test
    fun `a Kafka failure is swallowed and reported, never thrown`() {
        val failing = mockk<KafkaTemplate<String, String>>()
        every { failing.send(any(), any(), any()) } throws IllegalStateException("broker down")
        val publisher = OcrCompletedPublisher(failing, props(true), mapper)
        val sent = publisher.publish(job, record(), "row-id-1")
        assertFalse(sent, "the publisher reports the failure (the job itself stays PROCESSED)")
        verify(exactly = 1) { failing.send(any(), any(), any()) }
    }

    // ── publishUnreadable: the OCR-announce recovery (Skipped / Terminal) ───

    @Test
    fun `an unreadable document with no stored result is announced text-less for review routing`() {
        val publisher = OcrCompletedPublisher(kafka, props(true), mapper)
        val sent = publisher.publishUnreadable(job, null, "OCR_DISABLED")
        assertTrue(sent, "the unreadable recovery event is issued")

        val topicSlot = slot<String>()
        val keySlot = slot<String>()
        val valueSlot = slot<String>()
        verify(exactly = 1) { kafka.send(capture(topicSlot), capture(keySlot), capture(valueSlot)) }
        assertEquals("haawks.documents.ocr-completed", topicSlot.captured)
        assertEquals("ev-pub-1", keySlot.captured, "keyed by the event id")

        val event = mapper.readValue(valueSlot.captured, OcrCompletedEvent::class.java)
        assertEquals(TestData.DOC, event.documentId)
        assertEquals(null, event.text, "no usable OCR text is carried")
        assertEquals("FAILED", event.extractionStatus, "the recovery is marked FAILED, never SUCCESS")
        assertEquals(null, event.extractionResultId, "the recovery does not fabricate a result row id")
        assertEquals("sha-verified", event.sha256, "the verified hash still rides the event")
    }

    @Test
    fun `an unreadable announcement carries residual partial text when a failed record held some`() {
        val failedWithText = record(status = "PARTIAL")
        val publisher = OcrCompletedPublisher(kafka, props(true), mapper)
        assertTrue(publisher.publishUnreadable(job, failedWithText, "OCR_FAILED: engine error"))

        val valueSlot = slot<String>()
        verify(exactly = 1) { kafka.send(any(), any(), capture(valueSlot)) }
        val event = mapper.readValue(valueSlot.captured, OcrCompletedEvent::class.java)
        assertEquals("Company Name: Wire Co", event.text, "residual partial text reaches the classifier")
        assertEquals(4, event.ocr?.pages, "residual page provenance reaches the classifier")
    }

    @Test
    fun `the unreadable announcement is gated by the feature switch`() {
        val publisher = OcrCompletedPublisher(kafka, props(false), mapper)
        val sent = publisher.publishUnreadable(job, null, "OCR_DISABLED")
        assertFalse(sent, "feature off ⇒ no unreadable announcement")
        verify(exactly = 0) { kafka.send(any<String>(), any<String>(), any<String>()) }
    }
}
