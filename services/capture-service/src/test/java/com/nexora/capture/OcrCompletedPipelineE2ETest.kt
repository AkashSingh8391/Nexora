package com.nexora.capture

import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.nexora.capture.config.OcrProperties
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.domain.ProcessingStatus
import com.nexora.capture.event.DocumentCapturedEvent
import com.nexora.capture.event.OcrCompletedEvent
import com.nexora.capture.ocr.OcrClient
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.support.awaitCondition
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.capture.store.ExtractionResultStore
import com.nexora.capture.store.ProcessingJob
import com.nexora.capture.store.ProcessingJobStore
import com.nexora.shared.tenant.TenantContext
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.test.EmbeddedKafkaBroker
import org.springframework.kafka.test.context.EmbeddedKafka
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * P0-2 end-to-end on a real (embedded) Kafka broker: the DOCUMENT_CAPTURED
 * pipeline (fake Wasabi + a stub OCR client) PUBLISHES the
 * `OCR_COMPLETED` event itself, and the two downstream listeners
 * (group `capture-service` → metadata extraction; group
 * `capture-classification` → classification/matching) CONSUME it over the
 * wire and persist their rows. Nothing in this test publishes the OCR
 * event by hand — it is proof that the P0-2 publisher actually feeds the
 * downstream stages, not that hand-built payloads do.
 *
 * Distinct from [OcrCompletedConsumerTest] (which publishes hand-built
 * events to prove the CONSUMER side) and [OcrPipelineIntegrationTest]
 * (which proves the pipeline without a broker): this one joins the two.
 *
 * Broker scope: the embedded broker here is a real Kafka, but it lives and
 * dies inside the JVM test — it is NOT the P1 dev broker on :9094. Live
 * E2E against that broker is a separate verification step.
 */
@EmbeddedKafka(partitions = 1, topics = [TestData.OCR_TOPIC], brokerProperties = ["log.message.timeout.ms=1000"])
@SpringBootTest(
    classes = [CaptureServiceApplication::class, OcrCompletedPipelineE2ETest.E2EConfig::class],
    properties = [
        "spring.profiles.active=test",
        "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.auto-offset-reset=earliest",
        // P0-2: the pipeline's own publisher must be ON for the test.
        "nexora.ocr.enabled=true",
        "nexora.capture.ocr-completed-publish-enabled=true"
    ]
)
class OcrCompletedPipelineE2ETest {

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var extractionStore: ExtractionResultStore
    @Autowired private lateinit var jobStore: ProcessingJobStore
    @Autowired private lateinit var metadataStore: DocumentMetadataStore
    @Autowired private lateinit var classStore: DocumentClassificationStore
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var broker: EmbeddedKafkaBroker

    // KotlinModule + JavaTimeModule: OcrCompletedEvent is a Kotlin data class
    // carrying an Instant, and the wire payload is what the PIPELINE itself
    // published — a bare ObjectMapper() cannot construct it.
    private val mapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .registerModule(JavaTimeModule())

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.extraction_results")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        fakeStorage.reset()
        E2EOcrClient.state = E2EState.Success
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        fakeStorage.reset()
        E2EOcrClient.state = E2EState.Success
    }

    private fun event(eventId: String) = DocumentCapturedEvent(
        eventId = eventId,
        eventType = DocumentCapturedEvent.EVENT_TYPE,
        tenantId = TestData.TENANT,
        firmId = TestData.FIRM,
        documentId = TestData.DOC,
        clientFileId = TestData.CLIENT_FILE,
        occurredAt = Instant.now()
    )

    private fun seedDocumentAndClient() {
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

    private fun jobRow(eventId: String): ProcessingJob? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            jobStore.byTenantAndEvent(TestData.TENANT, eventId)
        } finally {
            TenantContext.clear()
        }
    }

    // ── Happy path: the pipeline's own event drives BOTH downstream stages ──

    @Test
    fun `the pipeline publishes OCR_COMPLETED and both downstream consumers persist real rows`() {
        seedDocumentAndClient()
        fakeStorage.setResult(TestData.STORAGE_KEY, "%PDF-1.7 wire statement".toByteArray())

        assertTrue(service.handle(event("ev-e2e-ok")), "a fresh job is accepted")

        // Downstream row #1: the metadata stage (group capture-service).
        val m = awaitCondition(30_000) {
            TenantContext.set(TestData.TENANT, TestData.FIRM)
            try {
                metadataStore.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM)
                    ?.takeIf { it.status == MetadataExtractionStatus.EXTRACTED }
            } finally {
                TenantContext.clear()
            }
        }
        assertEquals("ev-e2e-ok", m.ocrEventId, "the metadata row was written by the PIPELINE's event")
        assertEquals("Wire Co", m.metadata(mapper)?.companyName, "companyName extracted from the stored OCR text")
        assertNotNull(m.provenance(mapper).pages, "the OCR provenance (pages) travelled end to end")

        // Downstream row #2: the classification stage (group capture-classification).
        val c = awaitCondition(30_000) {
            TenantContext.set(TestData.TENANT, TestData.FIRM)
            try {
                classStore.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM)
            } finally {
                TenantContext.clear()
            }
        }
        assertEquals("ev-e2e-ok", c.ocrEventId, "the classification row was written by the PIPELINE's event")
        assertEquals("BANK_STATEMENT", c.documentType)
        // Multi-criteria: exact name "Wire Co" = 0.30, postcode "W1A 1AA" = 0.10
        // Total 0.40 < 1.0 → REVIEW_REQUIRED
        assertEquals("REVIEW_REQUIRED", c.matchingStatus)

        // The pipeline itself: PROCESSED + a persisted extraction row.
        assertEquals(ProcessingStatus.PROCESSED, jobRow("ev-e2e-ok")!!.status)
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            assertEquals("SUCCESS", extractionStore.byEvent("ev-e2e-ok")!!.status)
        } finally {
            TenantContext.clear()
        }
    }

    // ── FAILED OCR: the job still fails, but an UNREADABLE event is announced ─
    //
    // Before the OCR-announce fix a terminal OCR failure produced NO wire
    // event, so the document stranded silently in the General Inbox (no
    // classification / confidence / review-queue row). The contract now is:
    // the extraction audit row is still FAILED and the job still terminal,
    // BUT the pipeline ALSO publishes a text-less `OCR_COMPLETED` event
    // (extractionStatus = FAILED, text = null) so the downstream chain routes
    // the document to the Staff Review Queue with a clear "no OCR text" reason.

    @Test
    fun `a FAILED OCR result is persisted and an unreadable event is announced for review-queue routing`() {
        seedDocumentAndClient()
        fakeStorage.setResult(TestData.STORAGE_KEY, "opaque".toByteArray())
        E2EOcrClient.state = E2EState.Failed

        service.handle(event("ev-e2e-fail"))

        assertEquals(ProcessingStatus.FAILED, jobRow("ev-e2e-fail")!!.status)
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            assertEquals("FAILED", extractionStore.byEvent("ev-e2e-fail")!!.status, "the FAILED row is still recorded (audit)")
        } finally {
            TenantContext.clear()
        }
        // Give the publisher time, then prove the topic carries exactly ONE
        // unreadable OCR_COMPLETED event for this event id (the recovery).
        val unreadable = awaitCondition(30_000) {
            wireRecordsFor("ev-e2e-fail").firstOrNull()
        }
        assertEquals(1, wireRecordCount("ev-e2e-fail"), "exactly one unreadable OCR_COMPLETED event")
        val event = mapper.readValue(unreadable, OcrCompletedEvent::class.java)
        assertEquals("FAILED", event.extractionStatus, "the unreadable event is marked FAILED (a recovery, not a SUCCESS)")
        assertEquals(null, event.text, "no usable OCR text is carried — the downstream classifier sees nothing")
    }

    // ── Duplicate delivery: one job occurrence ⇒ exactly one wire event ─────

    @Test
    fun `a re-delivered capture event produces exactly one OCR event on the topic`() {
        seedDocumentAndClient()
        fakeStorage.setResult(TestData.STORAGE_KEY, "dup".toByteArray())

        assertTrue(service.handle(event("ev-e2e-dup")), "first delivery is accepted")
        assertEquals(
            false, service.handle(event("ev-e2e-dup")),
            "the re-delivered event is a duplicate (UNIQUE (tenant, event) backstop)"
        )

        // The first delivery's downstream row lands via the published event…
        awaitCondition(30_000) {
            TenantContext.set(TestData.TENANT, TestData.FIRM)
            try {
                metadataStore.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM)
            } finally {
                TenantContext.clear()
            }
        }
        // …and the topic carries exactly ONE event for this event id (the
        // duplicate was NOT re-announced — the store's null row id skips it).
        Thread.sleep(1_000)
        assertEquals(1, wireRecordCount("ev-e2e-dup"), "exactly one OCR_COMPLETED per job occurrence")
    }

    /**
     * The raw wire view: a fresh-consumer poll of the embedded broker. This
     * is broker-side proof (not DB-side inference) of the payloads the
     * PIPELINE published for [key]. [wireRecordCount] is the count of these.
     */
    private fun wireRecordsFor(key: String): List<String> {
        val configs = java.util.Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString())
            put(ConsumerConfig.GROUP_ID_CONFIG, "wire-records-${System.nanoTime()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
        }
        val consumer = KafkaConsumer<String, String>(configs)
        return try {
            consumer.subscribe(listOf(TestData.OCR_TOPIC))
            consumer.poll(Duration.ofSeconds(2)).mapNotNull { rec ->
                if (rec.key() == key) rec.value() else null
            }
        } finally {
            consumer.close()
        }
    }

    private fun wireRecordCount(key: String): Int = wireRecordsFor(key).size

    // ── Test doubles (same shape as OcrPipelineIntegrationTest) ──────────────

    enum class E2EState { Success, Failed }

    @Configuration
    class E2EConfig {
        @Bean
        @Primary
        fun e2eOcrClient(props: OcrProperties): OcrClient = E2EOcrClient(props)
    }

    /** The stub OCR toolchain: canned SUCCESS (usable statement text) / FAILED. */
    class E2EOcrClient(props: OcrProperties) : OcrClient(props) {
        companion object {
            @Volatile var state: E2EState = E2EState.Success
            private const val WIRE_TEXT =
                "Bank Statement\nCompany Name: Wire Co\nW1A 1AA\n" +
                    "Opening Balance 1200.00\nClosing Balance 2400.00\nTransaction list"
        }

        override fun extract(documentId: String, fileName: String, bytes: ByteArray): OcrClient.Outcome? =
            when (state) {
                E2EState.Failed -> OcrClient.Outcome(
                    "FAILED", NullNode.getInstance(),
                    OcrClient.OcrOutput(
                        documentId = documentId, fileName = fileName, fileType = null,
                        status = "FAILED", totalPages = 0, pagesJson = "[]", combinedText = null,
                        methodCountsJson = "{}", fallbackPages = 0, failedPages = 0,
                        avgConfidence = null, errors = "[\"cannot extract\"]", elapsedMs = 1
                    )
                )
                E2EState.Success -> OcrClient.Outcome(
                    "SUCCESS", NullNode.getInstance(),
                    OcrClient.OcrOutput(
                        documentId = documentId, fileName = fileName, fileType = "pdf",
                        status = "SUCCESS", totalPages = 2, pagesJson = "[]",
                        combinedText = WIRE_TEXT,
                        methodCountsJson = """{"NATIVE_PDF":2}""",
                        fallbackPages = 0, failedPages = 0, avgConfidence = 0.93,
                        errors = null, elapsedMs = 5
                    )
                )
            }
    }
}
