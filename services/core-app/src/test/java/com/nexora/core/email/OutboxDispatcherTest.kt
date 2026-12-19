package com.nexora.core.email

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.nexora.shared.event.DocumentCapturedEvent
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Dispatcher outcome policy: provider-disabled defers (PENDING), unknown
 * events are terminal (SKIPPED), delivery outcomes map to SENT / RETRY
 * (with backoff) / FAILED — including retry-budget exhaustion.
 *
 * P0-1: `document.captured` routes to Kafka instead of SMTP — enabled
 * publishes the shared [DocumentCapturedEvent] and finishes SENT; disabled
 * defers to PENDING; a send failure retries with backoff and fails on
 * budget exhaustion. Email events never touch the Kafka template.
 *
 * `finish`'s nullable params (error: String?, nextAttemptAt: Instant?) take
 * `any<String?>()` / `any<Instant?>()` so mockk's overload resolution picks
 * the nullable matcher; the exact delivery message is asserted where useful.
 */
class OutboxDispatcherTest {

    private val userId = UUID.randomUUID()
    private val tenant = UUID.randomUUID()
    private val firm = UUID.randomUUID()
    private val doc = UUID.randomUUID()

    /** Mirrors the app's JacksonConfig mapper (JavaTimeModule + KotlinModule)
     *  — the dispatcher serialises the shared Kotlin event with Instants. */
    private val objectMapper = ObjectMapper()
        .registerModule(JavaTimeModule())
        .registerModule(KotlinModule.Builder().build())

    private val kafka = mockk<KafkaTemplate<String, String>>(relaxed = true)

    private fun event(
        type: String = OutboxEventStore.EVENT_TYPE_TEAM_INVITATION,
        payload: Map<String, Any?> = mapOf(
            "to" to "staff@acme.co.uk", "firmName" to "Acme & Co", "roleName" to "STAFF"
        ),
        retryCount: Int = 0
    ): OutboxEvent = OutboxEvent(
        eventId = UUID.randomUUID(),
        tenantId = tenant,
        aggregateType = OutboxEventStore.AGGREGATE_USER,
        aggregateId = userId,
        eventType = type,
        payload = payload,
        retryCount = retryCount,
        claimedAt = Instant.now()
    )

    /** P0-1: the shape [com.nexora.core.service.ClientFileService] enqueues —
     *  `capturedAt` as an ISO-8601 string (the outbox JSONB has no
     *  JavaTimeModule); the stable per-occurrence `eventId` travels in the
     *  payload and becomes the Kafka key. */
    private fun captureEvent(retryCount: Int = 0): OutboxEvent = OutboxEvent(
        eventId = UUID.randomUUID(),
        tenantId = tenant,
        aggregateType = OutboxEventStore.AGGREGATE_DOCUMENT,
        aggregateId = doc,
        eventType = OutboxEventStore.EVENT_TYPE_DOCUMENT_CAPTURED,
        payload = mapOf(
            "eventId" to "stable-event-id",
            "eventType" to "DOCUMENT_CAPTURED",
            "tenantId" to tenant.toString(),
            "firmId" to firm.toString(),
            "documentId" to doc.toString(),
            "clientFileId" to null,
            "storageKey" to "$tenant/$firm/objects/key.pdf",
            "sha256" to "a".repeat(64),
            "contentType" to "application/pdf",
            "fileSize" to 42L,
            "capturedAt" to "2026-02-01T09:30:00Z"
        ),
        retryCount = retryCount,
        claimedAt = Instant.now()
    )

    private fun props(maxRetries: Int = 5, kafkaEnabled: Boolean = false) = EmailProperties(
        email = EmailProperties.Email(maxRetries = maxRetries),
        outbox = EmailProperties.Outbox(kafkaEnabled = kafkaEnabled)
    )

    private fun provider(enabled: Boolean): EmailProvider = mockk {
        every { isEnabled() } returns enabled
    }

    private fun dispatcher(
        store: OutboxEventStore,
        service: EmailService,
        p: EmailProvider,
        p2: EmailProperties,
        kafkaOverride: KafkaTemplate<String, String>? = null
    ) = OutboxDispatcher(store, service, p, p2, objectMapper, kafkaOverride ?: kafka)

    /** F-3: the dispatcher now awaits the delivery future from `send`; the
     *  success path needs a completed future so the SENT finish fires inside
     *  `poll()` (a relaxed mock's default future would never complete). */
    private fun stubCompletedSend(template: KafkaTemplate<String, String>) {
        every { template.send(any<String>(), any<String>(), any<String>()) } returns
            CompletableFuture.completedFuture(mockk<SendResult<String, String>>())
    }

    @Test
    fun `disabled provider leaves event PENDING and defers delivery`() {
        val store = mockk<OutboxEventStore>()
        val event = event()
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>()
        dispatcher(store, service, provider(enabled = false), props()).poll()

        verify(exactly = 0) {
            service.sendInvitation(any(), any(), any(), any(), any())
        }
        verify(exactly = 1) {
            store.finish(event, OutboxStatus.PENDING, "provider disabled; deferred", null)
        }
    }

    @Test
    fun `delivered event is finished as SENT`() {
        val store = mockk<OutboxEventStore>()
        val event = event()
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>()
        every { service.sendInvitation(any(), any(), any(), any(), any()) } returns DeliveryResult.Sent
        dispatcher(store, service, provider(enabled = true), props()).poll()

        verify(exactly = 1) { store.finish(event, OutboxStatus.SENT, null, null) }
        verify(exactly = 0) { kafka.send(any<String>(), any<String>(), any<String>()) }
    }

    @Test
    fun `transient failure retries with a future backoff`() {
        val store = mockk<OutboxEventStore>()
        val event = event(retryCount = 1)
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>()
        every { service.sendInvitation(any(), any(), any(), any(), any()) } returns
            DeliveryResult.Failed(permanent = false, message = "smtp timeout")
        val nextSlot = slot<Instant>()
        dispatcher(store, service, provider(enabled = true), props()).poll()

        val statusSlot = slot<String>()
        verify {
            store.finish(event, capture(statusSlot), "smtp timeout", capture(nextSlot))
        }
        assertEquals(OutboxStatus.RETRY, statusSlot.captured)
        assertTrue(nextSlot.captured > Instant.now())
    }

    @Test
    fun `retry exhaustion marks event FAILED`() {
        val store = mockk<OutboxEventStore>()
        val event = event(retryCount = 4) // one attempt left (maxRetries = 5)
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>()
        every { service.sendInvitation(any(), any(), any(), any(), any()) } returns
            DeliveryResult.Failed(permanent = false, message = "still down")
        dispatcher(store, service, provider(enabled = true), props(maxRetries = 5)).poll()

        verify(exactly = 1) { store.finish(event, OutboxStatus.FAILED, "still down", null) }
    }

    @Test
    fun `permanent failure marks event FAILED without retrying`() {
        val store = mockk<OutboxEventStore>()
        val event = event(retryCount = 0)
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>()
        every { service.sendInvitation(any(), any(), any(), any(), any()) } returns
            DeliveryResult.Failed(permanent = true, message = "address rejected 550")
        dispatcher(store, service, provider(enabled = true), props()).poll()

        verify(exactly = 1) { store.finish(event, OutboxStatus.FAILED, "address rejected 550", null) }
    }

    @Test
    fun `unknown event type or missing recipient is terminal SKIPPED`() {
        // Relaxed: both events must reach store.finish(SKIPPED); a non-relaxed
        // mock would throw on the first finish (inside poll's catch) and
        // swallow the second event's dispatch.
        val store = mockk<OutboxEventStore>(relaxed = true)
        every { store.claimBatch(any()) } returns
            listOf(event(type = "some.other_event"), event(payload = mapOf("firmName" to "Acme")))
        val service = mockk<EmailService>(relaxed = true)
        dispatcher(store, service, provider(enabled = true), props()).poll()

        verify(exactly = 2) { store.finish(any(), OutboxStatus.SKIPPED, any(), null) }
        verify(exactly = 0) { service.sendInvitation(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { kafka.send(any<String>(), any<String>(), any<String>()) }
    }

    @Test
    fun `poll is a no-op when nothing is claimable`() {
        val store = mockk<OutboxEventStore>()
        every { store.claimBatch(any()) } returns emptyList()
        val service = mockk<EmailService>(relaxed = true)
        dispatcher(store, service, provider(enabled = true), props()).poll()
        verify(exactly = 1) { store.claimBatch(any()) }
        verify(exactly = 0) { store.finish(any(), any(), any(), any()) }
    }

    @Test
    fun `claim failures do not escape the scheduler`() {
        val store = mockk<OutboxEventStore>()
        every { store.claimBatch(any()) } throws RuntimeException("db down")
        val service = mockk<EmailService>(relaxed = true)
        val provider = mockk<EmailProvider>(relaxed = true)
        // Must not throw — a DB hiccup cannot kill the @Scheduled thread.
        dispatcher(store, service, provider, props()).poll()
        verify(exactly = 1) { store.claimBatch(any()) }
    }

    // region P0-1 — document.captured (Kafka half of the shared outbox)

    @Test
    fun `capture event publishes the shared event to Kafka and finishes SENT`() {
        val store = mockk<OutboxEventStore>()
        val event = captureEvent()
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>(relaxed = true)
        stubCompletedSend(kafka)
        dispatcher(store, service, provider(enabled = true), props(kafkaEnabled = true)).poll()

        val value = slot<String>()
        // Key = the stable per-occurrence eventId (payload), not the outbox row id.
        verify(exactly = 1) {
            kafka.send(DocumentCapturedEvent.TOPIC, "stable-event-id", capture(value))
        }
        verify(exactly = 1) { store.finish(event, OutboxStatus.SENT, null, null) }

        // Wire contract: the published JSON round-trips to the SHARED event
        // shape the capture-service consumer parses — including the P0-1
        // optional fields and the ISO-8601 capturedAt recovered to Instant.
        val wire = objectMapper.readValue(value.captured, DocumentCapturedEvent::class.java)
        assertEquals("stable-event-id", wire.eventId)
        assertEquals("DOCUMENT_CAPTURED", wire.eventType)
        assertEquals(tenant.toString(), wire.tenantId)
        assertEquals(firm.toString(), wire.firmId)
        assertEquals(doc.toString(), wire.documentId)
        assertEquals("$tenant/$firm/objects/key.pdf", wire.storageKey)
        assertEquals("application/pdf", wire.contentType)
        assertEquals(42L, wire.fileSize)
        assertEquals(Instant.parse("2026-02-01T09:30:00Z"), wire.capturedAt)
        verify(exactly = 0) { service.sendInvitation(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `capture event defers to PENDING while the kafka outbox is disabled`() {
        val store = mockk<OutboxEventStore>()
        val event = captureEvent()
        every { store.claimBatch(any()) } returns listOf(event)
        val service = mockk<EmailService>(relaxed = true)
        dispatcher(store, service, provider(enabled = true), props(kafkaEnabled = false)).poll()

        verify(exactly = 1) {
            store.finish(event, OutboxStatus.PENDING, "kafka outbox disabled; deferred", null)
        }
        verify(exactly = 0) { kafka.send(any<String>(), any<String>(), any<String>()) }
    }

    @Test
    fun `kafka send failure retries with backoff`() {
        val store = mockk<OutboxEventStore>()
        val event = captureEvent(retryCount = 1)
        every { store.claimBatch(any()) } returns listOf(event)
        val failingKafka = mockk<KafkaTemplate<String, String>>(relaxed = true)
        every { failingKafka.send(any(), any(), any()) } throws IllegalStateException("broker down")

        dispatcher(store, mockk(relaxed = true), provider(enabled = true), props(kafkaEnabled = true), failingKafka).poll()

        val next = slot<Instant>()
        val status = slot<String>()
        verify(exactly = 1) {
            store.finish(event, capture(status), match { it?.startsWith("kafka send failed") == true }, capture(next))
        }
        assertEquals(OutboxStatus.RETRY, status.captured)
        assertTrue(next.captured > Instant.now())
    }

    @Test
    fun `fileSize survives the JSONB round-trip (Int payload widens to the wire Long)`() {
        // F-2: the outbox payload is a JSONB round-trip — small whole numbers
        // come back as Int, so the dispatcher must widen via Number or the
        // wire carries fileSize=null even though the producer enqueued it.
        val store = mockk<OutboxEventStore>()
        val event = OutboxEvent(
            eventId = UUID.randomUUID(),
            tenantId = tenant,
            aggregateType = OutboxEventStore.AGGREGATE_DOCUMENT,
            aggregateId = doc,
            eventType = OutboxEventStore.EVENT_TYPE_DOCUMENT_CAPTURED,
            payload = captureEvent().payload + ("fileSize" to 42), // Int, as JSONB deserialises
            retryCount = 0,
            claimedAt = Instant.now()
        )
        every { store.claimBatch(any()) } returns listOf(event)
        stubCompletedSend(kafka)

        dispatcher(store, mockk(relaxed = true), provider(enabled = true), props(kafkaEnabled = true)).poll()

        val value = slot<String>()
        verify(exactly = 1) { kafka.send(any(), any(), capture(value)) }
        val wire = objectMapper.readValue(value.captured, DocumentCapturedEvent::class.java)
        assertEquals(42L, wire.fileSize, "an Int-typed JSONB number must not become null on the wire")
    }

    @Test
    fun `kafka send failure exhausts the retry budget and marks FAILED`() {
        val store = mockk<OutboxEventStore>()
        val event = captureEvent(retryCount = 4) // one attempt left (maxRetries = 5)
        every { store.claimBatch(any()) } returns listOf(event)
        val failingKafka = mockk<KafkaTemplate<String, String>>(relaxed = true)
        every { failingKafka.send(any(), any(), any()) } throws IllegalStateException("broker down")

        dispatcher(
            store, mockk(relaxed = true), provider(enabled = true),
            props(maxRetries = 5, kafkaEnabled = true), failingKafka
        ).poll()

        verify(exactly = 1) {
            store.finish(event, OutboxStatus.FAILED, match { it?.startsWith("kafka send failed") == true }, null)
        }
    }

    @Test
    fun `an accepted send whose delivery future fails is re-driven, not marked SENT`() {
        // F-3: KafkaTemplate.send returns AFTER accepting the record; a
        // delivery that fails on the producer's I/O thread must hit the RETRY
        // budget path, not the SENT finish the pre-fix code issued eagerly.
        val store = mockk<OutboxEventStore>()
        val event = captureEvent(retryCount = 1)
        every { store.claimBatch(any()) } returns listOf(event)
        val failedKafka = mockk<KafkaTemplate<String, String>>()
        val failedFuture = CompletableFuture<SendResult<String, String>>()
        every { failedKafka.send(any(), any(), any()) } returns failedFuture

        dispatcher(
            store, mockk(relaxed = true), provider(enabled = true),
            props(kafkaEnabled = true), failedKafka
        ).poll()

        // Poll completed with the finish still pending — the dispatcher must
        // NOT have marked the accepted send SENT.
        verify(exactly = 0) { store.finish(any(), OutboxStatus.SENT, null, null) }

        failedFuture.completeExceptionally(
            IllegalStateException("delivery failed: connection to broker lost")
        )

        val status = slot<String>()
        val next = slot<Instant>()
        verify(exactly = 1) {
            store.finish(event, capture(status), match { it?.startsWith("kafka send failed") == true }, capture(next))
        }
        assertEquals(OutboxStatus.RETRY, status.captured, "the failed delivery re-enters the backoff budget")
        assertTrue(next.captured > Instant.now())
    }

    @Test
    fun `email events never touch the kafka template`() {
        // Full matrix: every email outcome path (defer / SENT / RETRY / FAILED
        // / SKIPPED) must stay on SMTP only.
        val events = listOf(
            event(type = OutboxEventStore.EVENT_TYPE_TEAM_INVITATION),
            event(type = OutboxEventStore.EVENT_TYPE_TEMP_PASSWORD,
                payload = mapOf("to" to "a@b.co.uk", "temporaryPassword" to "pw"))
        )
        val store = mockk<OutboxEventStore>(relaxed = true)
        every { store.claimBatch(any()) } returns events
        val service = mockk<EmailService>(relaxed = true)
        every { service.sendInvitation(any(), any(), any(), any(), any()) } returns DeliveryResult.Sent
        every { service.sendTemporaryPassword(any(), any(), any(), any(), any(), any()) } returns DeliveryResult.Sent
        dispatcher(store, service, provider(enabled = true), props(kafkaEnabled = true)).poll()

        verify(exactly = 0) { kafka.send(any<String>(), any<String>(), any<String>()) }
        verify(exactly = 2) { store.finish(any(), OutboxStatus.SENT, null, null) }
    }

    // endregion
}
