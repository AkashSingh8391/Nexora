package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.haawks.capture.event.OcrCompletedEvent
import com.haawks.capture.event.OcrProvenance
import com.haawks.capture.support.awaitCondition
import com.haawks.capture.support.TestData
import com.haawks.capture.store.DocumentClassificationStore
import com.haawks.shared.tenant.TenantContext
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
 * The on-the-wire path of the classification + matching stage: a real
 * publish on `haawks.documents.ocr-completed` is consumed by the
 * `capture-classification` `@KafkaListener` group and drives
 * [ClassificationMatchingService] (ownership check → classify → match →
 * idempotent persist). [ClassificationMatchingPipelineTest] covers the same
 * pipeline without a broker.
 *
 * Note: the metadata stage (group `capture-service`) listens on the SAME
 * topic; a different consumer group means both stages receive every event
 * (fan-out), which this test's context exercises end to end.
 */
@EmbeddedKafka(partitions = 1, topics = [TestData.OCR_TOPIC], brokerProperties = ["log.message.timeout.ms=1000"])
@SpringBootTest(properties = [
    "spring.profiles.active=test",
    "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
    "spring.kafka.listener.auto-startup=true",
    "spring.kafka.consumer.auto-offset-reset=earliest"
])
class ClassificationMatchingConsumerTest {

    @Autowired private lateinit var broker: EmbeddedKafkaBroker
    @Autowired private lateinit var classStore: DocumentClassificationStore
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

    private val text = "Bank Statement\nCompany Name: Wire Co\nW1A 1AA\n" +
        "Opening Balance 1200.00\nClosing Balance 2400.00\nTransaction list"

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.files")
    }

    @AfterEach
    fun tearDown() {
        producer.close()
        TenantContext.clear()
    }

    private fun seedDocument() {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type) " +
                "VALUES (?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY, "application/pdf"
        )
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?,?,?,?,?,?,?)",
            TestData.CLIENT_A, TestData.TENANT, TestData.FIRM, "Wire Co", "{'wire@example.com'}", "W1A 1AA", "{}"
        )
    }

    private fun classificationRow(documentId: String): DocumentClassificationStore.ClassificationRow? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            classStore.byDocument(documentId, TestData.TENANT, TestData.FIRM)
        } finally {
            TenantContext.clear()
        }
    }

    private fun publish(raw: String, key: String = "wire-key") {
        producer.send(ProducerRecord(TestData.OCR_TOPIC, key, raw)).get(10, TimeUnit.SECONDS)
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

    @Test
    fun `a published OCR event is classified, matched and persisted by the listener`() {
        seedDocument()
        publish(payloadMapper.writeValueAsString(event("cls-wire-1")))

        val r = awaitCondition(30_000) {
            classificationRow(TestData.DOC)
        }
        assertNotNull(r)
        assertEquals("BANK_STATEMENT", r!!.documentType)
        assertEquals("SOURCE_FINANCIAL_RECORDS", r.category)
        // Multi-criteria: exact name "Wire Co" = 0.30, postcode = 0.10 → 0.40 < 1.0
        assertEquals("REVIEW_REQUIRED", r.matchingStatus,
            "exact company name matches but 0.30+0.10=0.40 < 1.0 auto-file threshold")
        assertEquals(TestData.CLIENT_A, r.matchedClientId)
    }

    @Test
    fun `a re-published OCR event refreshes the row, never duplicates it`() {
        seedDocument()
        val e = event("cls-wire-dup")
        publish(payloadMapper.writeValueAsString(e))
        publish(payloadMapper.writeValueAsString(e))

        val r = awaitCondition(30_000) {
            classificationRow(TestData.DOC)
        }
        assertNotNull(r)
        val n = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_classification WHERE document_id = ?", TestData.DOC
        )["n"] as Number).toInt()
        assertEquals(1, n, "UNIQUE(tenant_id, document_id) — replay is a refresh, not a duplicate")
    }

    @Test
    fun `a malformed payload is dropped without a row`() {
        seedDocument()
        publish("{not json", key = "cls-wire-bad")
        // No row may exist for the document after a malformed event — the
        // listener drops it (malformed payload never reaches handle()).
        val none = classificationRow(TestData.DOC)
        assertNull(none)
    }

    @Test
    fun `a published event for a non-owned document fails closed on the wire too`() {
        seedDocument()
        publish(payloadMapper.writeValueAsString(event("cls-wire-missing", documentId = TestData.OTHER_DOC)))

        val r = awaitCondition(30_000) { classificationRow(TestData.OTHER_DOC) }
        assertNotNull(r)
        assertEquals("UNCLASSIFIED", r!!.classificationStatus)
        assertEquals("UNMATCHED", r.matchingStatus)
        assertEquals("DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM", r.errors)
    }
}
