package com.nexora.capture

import com.nexora.capture.MalformedPayloadService.Reason
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.kafka.core.KafkaTemplate
import kotlin.test.assertEquals

/**
 * The shared malformed-payload handler: every undeliverable record is
 * counted on `nexora.kafka.malformed.payload`, and — with the flag on —
 * forwarded to the DLQ topic with key = source topic and partition
 * preserved; a forwarding failure never escapes (the metric + log are the
 * durable record).
 */
class MalformedPayloadServiceTest {

    private fun service(kafka: KafkaTemplate<String, String>): Pair<MalformedPayloadService, SimpleMeterRegistry> {
        val registry = SimpleMeterRegistry()
        return MalformedPayloadService(kafka, registryProvider(kafka, registry)) to registry
    }

    /** The constructor takes an ObjectProvider; stand in with the real registry. */
    private fun registryProvider(kafka: KafkaTemplate<String, String>, registry: SimpleMeterRegistry) =
        mockk<org.springframework.beans.factory.ObjectProvider<MeterRegistry>> {
            @Suppress("UNCHECKED_CAST")
            every { orderedStream() } returns
                java.util.stream.Stream.of(registry) as java.util.stream.Stream<MeterRegistry>
        }

    @Test
    fun `a malformed record is dead-lettered with the source topic as key and the partition preserved`() {
        val kafka = mockk<KafkaTemplate<String, String>>(relaxed = true)
        val (svc, registry) = service(kafka)
        val keySlot = slot<String>()
        val valueSlot = slot<String>()

        svc.handle(
            topic = "nexora.documents.captured", partition = 0, offset = 42,
            payload = "smoke-value", reason = Reason.PARSE_FAILED, dlqEnabled = true
        )

        // topic + partition are equality-matched; key/value are captured.
        verify(exactly = 1) {
            kafka.send(
                MalformedPayloadService.DLQ_TOPIC, 0,
                capture(keySlot), capture(valueSlot)
            )
        }
        assertEquals("nexora.documents.captured", keySlot.captured, "key = source topic (per-topic order)")
        assertEquals("smoke-value", valueSlot.captured, "the ORIGINAL payload, undamaged")
        assertEquals(1.0, registry.get("nexora.kafka.malformed.payload").counter().count())
    }

    @Test
    fun `dlq disabled still counts but forwards nothing`() {
        val kafka = mockk<KafkaTemplate<String, String>>(relaxed = true)
        val (svc, registry) = service(kafka)

        svc.handle(
            topic = "nexora.documents.ocr-completed", partition = 1, offset = 7,
            payload = "not json", reason = Reason.MISSING_REQUIRED_KEYS, dlqEnabled = false
        )

        verify(exactly = 0) { kafka.send(any<String>(), any<Int>(), any<String>(), any<String>()) }
        assertEquals(1.0, registry.get("nexora.kafka.malformed.payload").counter().count())
    }

    @Test
    fun `a dead-letter forward failure never escapes`() {
        val kafka = mockk<KafkaTemplate<String, String>>()
        every { kafka.send(any<String>(), any<Int>(), any<String>(), any<String>()) } throws
            IllegalStateException("broker down")
        val (svc, registry) = service(kafka)

        // Must not throw — the counter + error log are the record.
        svc.handle(
            topic = "nexora.documents.captured", partition = 0, offset = 1,
            payload = "smoke-value", reason = Reason.PARSE_FAILED, dlqEnabled = true
        )
        assertEquals(1.0, registry.get("nexora.kafka.malformed.payload").counter().count())
    }
}
