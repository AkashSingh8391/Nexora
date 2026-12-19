package com.nexora.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.event.OcrCompletedEvent
import com.nexora.capture.event.OcrProvenance
import com.nexora.capture.support.awaitCondition
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.shared.tenant.TenantContext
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
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Kafka event consumption for the OCR stage, end to end on an embedded
 * broker: a real publish on `nexora.documents.ocr-completed` reaches the
 * `@KafkaListener` and drives the metadata pipeline (ownership check →
 * deterministic extraction → terminal metadata row in H2). This exercises the
 * actual on-the-wire consumer path; [MetadataExtractionPipelineTest] covers
 * the same pipeline via [OcrMetadataExtractionService.handle] without a broker.
 */
@EmbeddedKafka(partitions = 1, topics = [TestData.OCR_TOPIC], brokerProperties = ["log.message.timeout.ms=1000"])
@SpringBootTest(properties = [
    "spring.profiles.active=test",
    "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
    "spring.kafka.listener.auto-startup=true",
    "spring.kafka.consumer.auto-offset-reset=earliest"
])
class OcrCompletedConsumerTest {

    @Autowired private lateinit var broker: EmbeddedKafkaBroker
    @Autowired private lateinit var store: DocumentMetadataStore
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var objectMapper: ObjectMapper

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

    private val text = "Company Name: Wire Co\nDate: 2026-02-02\nTotal Amount: £42.00"

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.files")
        fakeStorage.reset()
    }

    @AfterEach
    fun tearDown() {
        producer.close()
        TenantContext.clear()
        fakeStorage.reset()
    }

    private fun seedDocument(mime: String = "application/pdf", documentId: String = TestData.DOC) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type) " +
                "VALUES (?,?,?,?,?,?)",
            documentId, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY, mime
        )
        fakeStorage.setResult(TestData.STORAGE_KEY, text.toByteArray(Charsets.UTF_8))
    }

    private fun metadataRow(documentId: String): DocumentMetadataStore.MetadataRow? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            store.byDocument(documentId, TestData.TENANT, TestData.FIRM)
        } finally {
            TenantContext.clear()
        }
    }

    private fun publish(event: OcrCompletedEvent) {
        producer.send(
            ProducerRecord(TestData.OCR_TOPIC, event.eventId, payloadMapper.writeValueAsString(event))
        ).get(10, TimeUnit.SECONDS)
    }

    private fun event(eventId: String, text: String? = this.text, documentId: String = TestData.DOC) =
        OcrCompletedEvent(
            eventId = eventId,
            eventType = OcrCompletedEvent.EVENT_TYPE,
            tenantId = TestData.TENANT,
            firmId = TestData.FIRM,
            documentId = documentId,
            clientFileId = TestData.CLIENT_FILE,
            text = text,
            ocr = OcrProvenance(provider = "wire-test", pages = 1),
            occurredAt = Instant.now()
        )

    // ── Kafka event consumption ─────────────────────────────────────────────

    @Test
    fun `a published OCR event is consumed and produces an EXTRACTED metadata row`() {
        seedDocument()
        publish(event("wire-1"))

        val r = awaitCondition(30_000) {
            metadataRow(TestData.DOC)?.takeIf { it.status == MetadataExtractionStatus.EXTRACTED }
        }
        assertNotNull(r)
        assertEquals("Wire Co", r.metadata(objectMapper)!!.companyName)
        assertEquals("42.00", r.metadata(objectMapper)!!.totalAmount)
        assertEquals("wire-1", r.ocrEventId)
    }

    @Test
    fun `a re-published identical OCR event refreshes the row, never duplicates it`() {
        seedDocument(documentId = TestData.DOC4)
        val e = event("wire-dup", documentId = TestData.DOC4)
        publish(e)
        publish(e)

        val r = awaitCondition(30_000) {
            metadataRow(TestData.DOC4)?.takeIf { it.status == MetadataExtractionStatus.EXTRACTED }
        }
        assertNotNull(r)
        val n = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_metadata WHERE document_id = ?", TestData.DOC4
        )["n"] as Number).toInt()
        assertEquals(1, n, "UNIQUE(tenant_id, document_id) — re-OCR is a refresh, not a duplicate")
    }

    @Test
    fun `a published event for a document with no files row is consumed and FAILED`() {
        // No seed row: the ownership lookup fails closed on the wire path too.
        publish(event("wire-missing", documentId = TestData.OTHER_DOC))

        val r = awaitCondition(30_000) { metadataRow(TestData.OTHER_DOC) }
        assertNotNull(r)
        assertEquals(MetadataExtractionStatus.FAILED, r.status)
        assertTrue(r.errors!!.startsWith("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM"))
    }

    @Test
    fun `a published event without text for a non-text document parks PENDING`() {
        // A duplicate from the previous Kafka test may still be in flight.
        seedDocument(documentId = TestData.DOC3)
        publish(event("wire-pending", text = null, documentId = TestData.DOC3))

        val r = awaitCondition(30_000) { metadataRow(TestData.DOC3) }
        assertNotNull(r)
        assertEquals(MetadataExtractionStatus.PENDING, r.status)
        assertEquals(0, fakeStorage.fetchCalls.get(), "PDF is out of scope — the provider returns no text")
    }
}
