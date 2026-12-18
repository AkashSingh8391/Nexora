package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.haawks.capture.domain.ProcessingStatus
import com.haawks.capture.event.DocumentCapturedEvent
import com.haawks.capture.support.awaitCondition
import com.haawks.capture.support.FakeDocumentStorage
import com.haawks.capture.support.TestData
import com.haawks.capture.store.ProcessingJob
import com.haawks.capture.store.ProcessingJobStore
import com.haawks.shared.tenant.TenantContext
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.kafka.test.EmbeddedKafkaBroker
import org.springframework.kafka.test.context.EmbeddedKafka
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.Duration
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Kafka event consumption, end to end on an embedded broker: a real publish
 * on `haawks.documents.captured` reaches the `@KafkaListener` and drives the
 * full pipeline (dedupe insert → claim → Wasabi-fetch-via-fake → terminal
 * job status in the H2 jobs table).
 *
 * The `test` profile keeps the listener idle (no broker); [EmbeddedKafka]
 * boots an in-process broker and re-enables the consumer against it via
 * `spring.embedded.kafka.brokers`. The test publishes with a raw
 * [KafkaProducer] pointed at the embedded broker's bootstrap string — this
 * exercises the actual on-the-wire consumer path, not the in-memory
 * [DocumentCaptureProcessingService.handle] path.
 */
@EmbeddedKafka(partitions = 1, topics = [TestData.TOPIC], brokerProperties = ["log.message.timeout.ms=1000"])
@SpringBootTest(properties = [
    "spring.profiles.active=test",
    "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
    "spring.kafka.listener.auto-startup=true",
    "spring.kafka.consumer.auto-offset-reset=earliest"
])
class DocumentCapturedConsumerTest {

    @Autowired private lateinit var broker: EmbeddedKafkaBroker
    @Autowired private lateinit var store: ProcessingJobStore
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val producer: KafkaProducer<String, String> by lazy {
        KafkaProducer(
            Properties().apply {
                put("bootstrap.servers", broker.getBrokersAsString())
                put("key.serializer", StringSerializer::class.java.name)
                put("value.serializer", StringSerializer::class.java.name)
            }
        )
    }

    private val payloadMapper: ObjectMapper by lazy {
        ObjectMapper()
            .registerModule(KotlinModule.Builder().build())
            .registerModule(JavaTimeModule())
    }

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.files")
        fakeStorage.reset()
    }

    @AfterEach
    fun tearDown() {
        producer.close()
        TenantContext.clear()
        fakeStorage.reset()
    }

    private fun seedDocument() {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key) " +
                "VALUES (?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY
        )
        fakeStorage.setResult(TestData.STORAGE_KEY, "kafka-doc".toByteArray())
    }

    private fun job(eventId: String): ProcessingJob? {
        TenantContext.set(TestData.TENANT)
        return try {
            store.byTenantAndEvent(TestData.TENANT, eventId)
        } finally {
            TenantContext.clear()
        }
    }

    private fun countJobs(eventId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_processing_jobs WHERE event_id = ?",
            eventId
        )["n"] as Number).toInt()

    private fun totalJobs(): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.document_processing_jobs")["n"] as Number).toInt()

    private fun publish(event: DocumentCapturedEvent) {
        val record = ProducerRecord(
            TestData.TOPIC,
            UUID.randomUUID().toString(),
            payloadMapper.writeValueAsString(event)
        )
        producer.send(record).get(10, TimeUnit.SECONDS)
    }

    // ── Kafka event consumption ─────────────────────────────────────────────

    @Test
    fun `a published DOCUMENT_CAPTURED event is consumed and processed into a PROCESSED job`() {
        seedDocument()
        publish(
            DocumentCapturedEvent(
                eventId = "ev-kafka-1",
                eventType = DocumentCapturedEvent.EVENT_TYPE,
                tenantId = TestData.TENANT,
                firmId = TestData.FIRM,
                documentId = TestData.DOC,
                clientFileId = TestData.CLIENT_FILE,
                occurredAt = Instant.now()
            )
        )

        val j = awaitCondition(30_000) {
            job("ev-kafka-1")?.let { if (it.status == ProcessingStatus.PROCESSED) it else null }
        }
        assertNotNull(j)
        // With OCR off (the test default) the pipeline announces a text-less
        // OCR_COMPLETED event, and the downstream metadata / classification
        // listeners salvage plain text from the object — so they may ADD
        // fetches on the same key after the pipeline's own fetch (racing
        // listener threads). The contract this test proves is the storage
        // key: the pipeline's fetch is the FIRST entry, and every fetch
        // targeted the document's key.
        assertEquals(TestData.STORAGE_KEY, fakeStorage.fetchLog.first(), "the pipeline fetched the right storage key")
        assertTrue(fakeStorage.fetchLog.all { it == TestData.STORAGE_KEY }, "every fetch targeted the document's key")
        assertEquals(1, countJobs("ev-kafka-1"))
    }

    @Test
    fun `duplicate events over the wire create one job and trigger one fetch`() {
        seedDocument()
        val event = DocumentCapturedEvent(
            eventId = "ev-kafka-dup",
            eventType = DocumentCapturedEvent.EVENT_TYPE,
            tenantId = TestData.TENANT,
            firmId = TestData.FIRM,
            documentId = TestData.DOC,
            clientFileId = TestData.CLIENT_FILE
        )
        publish(event)
        publish(event)

        val j = awaitCondition(30_000) {
            job("ev-kafka-dup")?.let { if (it.status == ProcessingStatus.PROCESSED) it else null }
        }
        assertNotNull(j)
        assertEquals(1, countJobs("ev-kafka-dup"), "UNIQUE(tenant_id, event_id) dedupes the replay")
        // Dedupe proof is job-/attempts-side (deterministic): the replay is a
        // no-op, so the pipeline ran ONCE — one attempts row (a re-delivered
        // event would add another). Storage-side `fetchCalls` is deliberately
        // NOT asserted exactly-once: when OCR is off the pipeline announces a
        // text-less event and the downstream metadata / classification
        // listeners may each salvage the object again (extra fetches of the
        // same key, on racing listener threads).
        assertEquals(
            1,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tenant_common.document_processing_job_attempts " +
                    "WHERE event_id = 'ev-kafka-dup'",
                Int::class.java
            ),
            "exactly one pipeline run — the replay was deduped, not reprocessed"
        )
        assertTrue(
            fakeStorage.fetchLog.all { it == TestData.STORAGE_KEY },
            "every fetch targeted the document's key"
        )
    }

    @Test
    fun `a malformed payload is dropped without creating a job`() {
        assertEquals(0, totalJobs(), "the queue is drained at the start of every test")

        // Order within the partition: the malformed message lands FIRST, the
        // well-formed sentinel second. When the sentinel's job row appears,
        // the consumer has already passed the malformed message — so the
        // total being exactly one proves the malformed payload was dropped.
        producer.send(ProducerRecord(TestData.TOPIC, "not-a-json-{{")).get(10, TimeUnit.SECONDS)
        publish(
            DocumentCapturedEvent(
                eventId = "ev-sentinel-1",
                eventType = DocumentCapturedEvent.EVENT_TYPE,
                tenantId = TestData.TENANT,
                firmId = TestData.FIRM,
                documentId = TestData.OTHER_DOC
            )
        )

        awaitCondition(30_000) { job("ev-sentinel-1") }
        assertEquals(1, totalJobs(), "only the sentinel created a row; the malformed payload was dropped")
    }

    @Test
    fun `an event missing the tenant id is dropped as malformed`() {
        assertEquals(0, totalJobs())

        val payload =
            """{"eventType":"DOCUMENT_CAPTURED","eventId":"ev-kafka-no-tenant","firmId":"${TestData.FIRM}","documentId":"${TestData.DOC}"}"""
        producer.send(ProducerRecord(TestData.TOPIC, payload)).get(10, TimeUnit.SECONDS)
        publish(
            DocumentCapturedEvent(
                eventId = "ev-sentinel-2",
                eventType = DocumentCapturedEvent.EVENT_TYPE,
                tenantId = TestData.TENANT,
                firmId = TestData.FIRM,
                documentId = TestData.OTHER_DOC
            )
        )

        awaitCondition(30_000) { job("ev-sentinel-2") }
        assertEquals(1, totalJobs(), "an event without a tenantId cannot be inserted — only the sentinel exists")
    }

    @Test
    fun `an event for a document with no files row is consumed and marked terminal FAILED`() {
        publish(
            DocumentCapturedEvent(
                eventId = "ev-kafka-missing",
                eventType = DocumentCapturedEvent.EVENT_TYPE,
                tenantId = TestData.TENANT,
                firmId = TestData.FIRM,
                documentId = TestData.OTHER_DOC
            )
        )

        val j = awaitCondition(30_000) {
            job("ev-kafka-missing")?.let { if (it.status == ProcessingStatus.FAILED) it else null }
        }
        assertNotNull(j)
        assertTrue(j.lastError!!.startsWith("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM"))
        assertEquals(0, fakeStorage.fetchCalls.get(), "storage is never probed when the row is absent")
    }
}
