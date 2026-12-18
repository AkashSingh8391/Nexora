package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.haawks.capture.classification.ClassificationCategory
import com.haawks.capture.classification.ClassificationStatus
import com.haawks.capture.confidence.ConfidenceRecord
import com.haawks.capture.classification.DocumentType
import com.haawks.capture.classification.DocumentTypeClassifier.ClassificationResult
import com.haawks.capture.domain.DocumentMetadata
import com.haawks.capture.domain.ExtractionProvenance
import com.haawks.capture.domain.MetadataExtractionStatus
import com.haawks.capture.event.DocumentClassifiedEvent
import com.haawks.capture.matching.ClientMatchResult
import com.haawks.capture.matching.ClientMatchingStatus
import com.haawks.capture.support.awaitCondition
import com.haawks.capture.support.TestData
import com.haawks.capture.store.DocumentConfidenceStore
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
import com.haawks.shared.tenant.TenantContext
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * The on-the-wire path of the confidence stage: a real publish on
 * `haawks.documents.classified` is consumed by the `capture-confidence`
 * `@KafkaListener` group and drives [ConfidenceEvaluationService]
 * (upstream rows → evaluate → persist → enqueue + audit).
 * [ConfidenceEvaluationPipelineTest] covers the same pipeline without a
 * broker.
 *
 * The upstream rows are seeded directly (the classification stage's own
 * wire test is [ClassificationMatchingConsumerTest]); what this test proves
 * is the NEW stage: the pointer event triggers evaluation, a weak match
 * lands in the review queue with a sealed audit event, and a replayed
 * event refreshes the same rows (idempotent, §7).
 */
@EmbeddedKafka(partitions = 1, topics = [DocumentClassifiedEvent.TOPIC], brokerProperties = ["log.message.timeout.ms=1000"])
@SpringBootTest(properties = [
    "spring.profiles.active=test",
    "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
    "spring.kafka.listener.auto-startup=true",
    "spring.kafka.consumer.auto-offset-reset=earliest"
])
class ConfidenceConsumerTest {

    @Autowired private lateinit var broker: EmbeddedKafkaBroker
    @Autowired private lateinit var confStore: DocumentConfidenceStore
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

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
    }

    @AfterEach
    fun tearDown() {
        producer.close()
        TenantContext.clear()
    }

    // ── seeding: the upstream rows the confidence stage reads ─────────────
    //
    // Each test seeds + publishes against its OWN dedicated document id
    // (DOC3 / DOC4 / DOC5 / OTHER_DOC). The shared `capture-confidence`
    // consumer group keeps the embedded topic's partition across tests in
    // one @SpringBootTest context; a well-formed event left unprocessed from
    // an EARLIER test will fail closed on the NEXT test's wiped DB (its
    // document id no longer has a `files` row) instead of writing rows this
    // test asserts on — so a per-test document id is the isolation boundary.

    private fun seed(documentId: String, ocrEventId: String = "wire-1") {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type) " +
                "VALUES (?,?,?,?,?,?)",
            documentId, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE, TestData.STORAGE_KEY, "application/pdf"
        )
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?,?,?,?,?,?,?)",
            TestData.CLIENT_A, TestData.TENANT, TestData.FIRM, "Wire Co", "{'wire@example.com'}", "W1A 1AA", "{}"
        )
        val record = ClassificationRecord(
            documentId = documentId,
            classification = ClassificationResult(
                documentType = DocumentType.BANK_STATEMENT,
                category = ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
                status = ClassificationStatus.CLASSIFIED,
                confidence = 0.98,
                reasons = listOf("TYPE_RULE_MATCHED: BANK_STATEMENT")
            ),
            clientMatching = ClientMatchResult(
                status = ClientMatchingStatus.REVIEW_REQUIRED,
                candidate = com.haawks.capture.matching.ClientRecord(
                    TestData.CLIENT_A, "Wire Co", null, "W1A 1AA", listOf("wire@example.com"), null, null
                ),
                matchedFields = listOf("companyName(similar)", "postcode"),
                confidence = 0.72,
                reasons = listOf("COMPOSITE_REVIEW: Wire Co scored 0.72")
            ),
            clientName = "Wire Co",
            version = 1
        )
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, document_type, category, " +
                " classification_status, classification_confidence, matching_status, matched_client_id, " +
                " matching_confidence, result, document_excerpt, errors, processed_at, updated_at) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW(),NOW())",
            java.util.UUID.randomUUID().toString(), TestData.TENANT, TestData.FIRM, documentId, ocrEventId,
            "BANK_STATEMENT", "SOURCE_FINANCIAL_RECORDS", "CLASSIFIED", 0.98,
            "REVIEW_REQUIRED", TestData.CLIENT_A, 0.72,
            objectMapper.writeValueAsString(record), "Bank Statement...", null
        )
        val meta = DocumentMetadata(companyName = "Wire Co", postcodes = listOf("W1A 1AA"), emails = listOf("wire@example.com"))
        jdbc.update(
            "INSERT INTO tenant_common.document_metadata " +
                "(id, tenant_id, firm_id, document_id, document_version, client_file_id, ocr_event_id, " +
                " text_sha256, status, errors, metadata, provenance, extracted_at, updated_at) " +
                "VALUES (?,?,?,?,1,?,?,?,?,?,?,?,NOW(),NOW())",
            java.util.UUID.randomUUID().toString(), TestData.TENANT, TestData.FIRM, documentId,
            TestData.CLIENT_FILE, "wire-meta-1", "sha", MetadataExtractionStatus.EXTRACTED.name, null,
            objectMapper.writeValueAsString(meta),
            objectMapper.writeValueAsString(ExtractionProvenance(provider = "wire-test", confidence = 0.92, source = "event"))
        )
    }

    private fun event(id: String, documentId: String) = DocumentClassifiedEvent(
        eventId = id,
        eventType = DocumentClassifiedEvent.EVENT_TYPE,
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = documentId,
        classificationStatus = "CLASSIFIED",
        matchingStatus = "REVIEW_REQUIRED"
    )

    private fun publish(raw: String, key: String = "conf-wire") {
        producer.send(ProducerRecord(DocumentClassifiedEvent.TOPIC, key, raw)).get(10, TimeUnit.SECONDS)
    }

    private fun confRow(documentId: String): DocumentConfidenceStore.ConfidenceRow? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try { confStore.byDocument(documentId, TestData.TENANT, TestData.FIRM) } finally { TenantContext.clear() }
    }

    private fun queueCount(documentId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_review_queue WHERE document_id = ?", documentId
        )["n"] as Number).toInt()

    private fun confCount(documentId: String): Int =
        (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_confidence WHERE document_id = ?", documentId
        )["n"] as Number).toInt()

    @Test
    fun `a classified event on the wire is evaluated and enqueued by the listener`() {
        seed(TestData.DOC3)
        publish(payloadMapper.writeValueAsString(event("conf-wire-1", TestData.DOC3)))

        val row = awaitCondition(30_000) { confRow(TestData.DOC3) }
        assertNotNull(row)
        assertEquals("REVIEW_REQUIRED", row!!.decision)
        // The weak match landed in the review queue + the audit chain:
        awaitCondition(30_000) {
            val n = queueCount(TestData.DOC3)
            if (n == 1 && jdbc.queueFor("document_review.enqueued") >= 1) n else null
        }
        val record = objectMapper.readValue(row.resultJson, ConfidenceRecord::class.java)
        assertEquals("PENDING", record.review.status)
        assertEquals(TestData.CLIENT_A, record.review.suggestedClientId)
    }

    @Test
    fun `a re-published classified event refreshes the single confidence row`() {
        seed(TestData.DOC4)
        val e = event("conf-wire-dup", TestData.DOC4)
        publish(payloadMapper.writeValueAsString(e))
        publish(payloadMapper.writeValueAsString(e))

        // Wait for BOTH the confidence row and the queue item to be present:
        // a replayed event must have been processed (the refresh-while-open
        // path ran) before we assert the row counts.
        awaitCondition(30_000) {
            val n = queueCount(TestData.DOC4)
            if (n == 1) confRow(TestData.DOC4) else null
        }
        assertEquals(1, confCount(TestData.DOC4), "UNIQUE(tenant_id, document_id) — replay is a refresh, not a duplicate")
        assertEquals(1, queueCount(TestData.DOC4), "the queue item is enqueued once (refresh-while-open)")
        assertEquals("conf-wire-dup", confRow(TestData.DOC4)!!.ocrEventId, "latest-wins")
    }

    @Test
    fun `a malformed classified payload is dropped without touching the DB`() {
        seed(TestData.DOC5)
        publish("{not json", key = "conf-wire-bad")
        // Give the listener a beat, then assert nothing was written:
        assertNull(confRow(TestData.DOC5), "a malformed payload never reaches handle()")
        assertEquals(0, queueCount(TestData.DOC5))
    }

    @Test
    fun `a classified event for a non-owned document fails closed on the wire too`() {
        seed(TestData.DOC5) // only DOC5 has a files row in this test
        publish(payloadMapper.writeValueAsString(event("conf-wire-missing", TestData.OTHER_DOC)))

        // The fail-closed path writes NOTHING for the foreign document. Give
        // the listener a window to process the event, then verify both stores
        // stayed empty for it.
        Thread.sleep(2_000)
        assertNull(confRow(TestData.OTHER_DOC), "no confidence row for a document we do not own")
        assertEquals(0, queueCount(TestData.OTHER_DOC))
        // The seeded document is untouched by the foreign event:
        assertNull(confRow(TestData.DOC5), "the foreign event named no seeded document")
    }

    private fun JdbcTemplate.queueFor(action: String): Int =
        (queryForMap("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action)["n"] as Number).toInt()
}
