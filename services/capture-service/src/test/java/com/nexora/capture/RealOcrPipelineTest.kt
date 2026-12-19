package com.nexora.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.domain.ProcessingStatus
import com.nexora.capture.event.DocumentCapturedEvent
import com.nexora.capture.event.MetadataExtractedEvent
import com.nexora.capture.support.FakeDocumentStorage
import com.nexora.capture.support.TestData
import com.nexora.capture.support.awaitCondition
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.capture.store.ExtractionResultStore
import com.nexora.capture.store.ProcessingJob
import com.nexora.capture.store.ProcessingJobStore
import com.nexora.shared.tenant.TenantContext
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.test.EmbeddedKafkaBroker
import org.springframework.kafka.test.context.EmbeddedKafka
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 3 — the capture → **REAL OCR** → metadata chain with NO stubs:
 * the `OcrClient` bean is the production class (spawns the Python
 * hybrid-OCR CLI over the on-disk `ocr/fixtures/meta_scanned.pdf`
 * ground-truth fixture), and the pipeline's own `OCR_COMPLETED` event
 * carries the REAL extracted text onto the embedded broker, where the
 * metadata consumer extracts + persists it and the `METADATA_EXTRACTED`
 * pointer event follows.
 *
 * Complements the two existing suites:
 *  - [OcrPipelineIntegrationTest] (stub client): proves the pipeline
 *    WIRING without a toolchain;
 *  - [OcrCompletedPipelineE2ETest] (stub client + broker): proves the
 *    EVENT chain without real OCR.
 * Here both halves are real: real toolchain AND real broker.
 *
 * Toolchain contract (skip, never fabricate): the test reads the same
 * env the service binds (`OCR_PYTHON` / `OCR_TESSERACT` via
 * `application.yml` placeholders). All three of these must hold:
 *  - `OCR_PYTHON` points at an existing venv python (PyMuPDF/OpenCV…);
 *  - a tesseract binary is resolvable (`OCR_TESSERACT`, else
 *    `TESSERACT_BIN`, else PATH);
 *  - the generated ground-truth fixture `ocr/fixtures/meta_scanned.pdf`
 *    exists (regenerate with `ocr/tools/make_fixtures.py`).
 * Otherwise the test SKIPS (JUnit assumption) and the stub suites remain
 * the wiring proof. Nothing in this test pretends OCR ran when the
 * toolchain is absent.
 */
@EmbeddedKafka(
    partitions = 1,
    topics = [TestData.OCR_TOPIC, TestData.METADATA_TOPIC],
    brokerProperties = ["log.message.timeout.ms=1000"]
)
@SpringBootTest(
    classes = [CaptureServiceApplication::class],
    properties = [
        "spring.profiles.active=test",
        "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.auto-offset-reset=earliest",
        // Real toolchain: OCR_PYTHON / OCR_TESSERACT arrive via the
        // application.yml env placeholders when the JVM's environment
        // carries them; absent → the assumption below skips the test.
        "nexora.ocr.enabled=true",
        // The fixture is a native-100-DPI page; rendering at 300 would
        // upscale it 3x and blur the small labels.
        "nexora.ocr.dpi=100",
        "nexora.ocr.workers=1",
        "nexora.ocr.page-timeout-seconds=90",
        // The event chain under test: the pipeline's OWN OCR_COMPLETED
        // (P0-2) + the METADATA_EXTRACTED pointer, both real.
        "nexora.capture.ocr-completed-publish-enabled=true",
        "nexora.capture.metadata-publish-enabled=true"
    ]
)
class RealOcrPipelineTest {

    companion object {
        /** The `ocr/` package directory, absolute (the test JVM's working
         *  dir is the module root under Gradle; the fallbacks cover the
         *  IDE-run case from the service root). */
        val ocrPackageDir: Path =
            listOf("ocr", "../..")
                .map { Path.of(it).resolve("ocr") }
                .firstOrNull { it.resolve("ocr_service.py").toFile().exists() }
                ?: Path.of("ocr")

        /** The ground-truth scanned fixture (rendered pages, no text layer). */
        val fixturePath: String = ocrPackageDir.resolve("fixtures").resolve("meta_scanned.pdf").absolutePathString()

        /** Real-OCR is runnable: venv + tesseract + fixture all present.
         *  Mirrors what [com.nexora.capture.ocr.OcrClient] actually needs. */
        fun isReady(): Boolean {
            if (System.getenv("HAAWKS_LOCAL_OCR_DOCKER") == "true") return File(fixturePath).isFile
            val venv = System.getenv("OCR_PYTHON").orEmpty()
            if (venv.isBlank() || !File(venv).exists()) return false
            val tess = System.getenv("OCR_TESSERACT").orEmpty()
                .ifBlank { System.getenv("TESSERACT_BIN").orEmpty() }
            if (tess.isNotBlank()) {
                if (!File(tess).exists()) return false
            } else {
                val onPath = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                    .any { File(it, "tesseract").canExecute() }
                if (!onPath) return false
            }
            return File(fixturePath).isFile
        }
    }

    @Autowired private lateinit var service: DocumentCaptureProcessingService
    @Autowired private lateinit var fakeStorage: FakeDocumentStorage
    @Autowired private lateinit var extractionStore: ExtractionResultStore
    @Autowired private lateinit var jobStore: ProcessingJobStore
    @Autowired private lateinit var metadataStore: DocumentMetadataStore
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var broker: EmbeddedKafkaBroker

    /** The app's mapper (KotlinModule + JSR-310 registered) — a plain
     *  `ObjectMapper()` cannot construct the Kotlin event data classes. */
    @Autowired private lateinit var mapper: ObjectMapper

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.extraction_results")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        fakeStorage.reset()
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
        fakeStorage.reset()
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

    private fun seedDocument() {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, client_file_id, storage_key, mime_type, filename) " +
                "VALUES (?,?,?,?,?,?,?)",
            TestData.DOC, TestData.TENANT, TestData.FIRM, TestData.CLIENT_FILE,
            TestData.STORAGE_KEY, "application/pdf", "meta_scanned.pdf"
        )
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?,?,?,?,?,?,?)",
            TestData.CLIENT_A, TestData.TENANT, TestData.FIRM, "Hodges & Ferris LLP",
            "{'ferris@example.com'}", "W1A 1AA", "{}"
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

    private fun storedResult(eventId: String): ExtractionResultStore.ExtractionRow? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            extractionStore.byEvent(eventId)
        } finally {
            TenantContext.clear()
        }
    }

    private fun metadataRow(): DocumentMetadataStore.MetadataRow? {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        return try {
            metadataStore.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM)
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `a captured document is ocr extracted by the real toolchain and its metadata is extracted from the real text`() {
        assumeTrue(
            isReady(),
            "OCR toolchain not provisioned (need OCR_PYTHON venv + tesseract + ocr/fixtures/meta_scanned.pdf) — " +
                "the real-OCR path is verified out-of-band via ocr/tools/verify.py; the wiring is proven by " +
                "OcrPipelineIntegrationTest / OcrCompletedPipelineE2ETest"
        )
        val fixture = File(fixturePath)
        seedDocument()
        fakeStorage.setResult(TestData.STORAGE_KEY, fixture.readBytes())

        // The full pipeline: dedupe → claim → fetch (fake Wasabi) → sha →
        // the REAL OcrClient (python CLI + Tesseract) → persist → PROCESSED.
        assertTrue(service.handle(event("ev-ph3-real")), "a fresh job is accepted")

        val j = jobRow("ev-ph3-real")!!
        assertEquals(ProcessingStatus.PROCESSED, j.status, "the real OCR run completes the job")

        // §3 "actual document text is extracted" — the persisted extraction
        // row carries the REAL Tesseract output of this fixture, not a
        // canned stub string.
        val row = storedResult("ev-ph3-real")!!
        assertEquals("SUCCESS", row.status)
        assertEquals(1, row.totalPages)
        assertNotNull(row.combinedText, "the real extraction produced text")
        assertTrue(
            row.methodCountsJson.orEmpty().contains("TESSERACT"),
            "the Tesseract engine ran for the scanned page, got: ${row.methodCountsJson}"
        )
        assertTrue(row.combinedText!!.contains("12342.50"), "the document's total amount survived OCR")
        assertTrue(row.combinedText!!.contains("ACME LEGAL LIMITED"), "the company name survived OCR")

        // §5 connectivity: the pipeline's OWN OCR_COMPLETED event drove the
        // metadata stage — nothing in this test publishes by hand.
        val m = awaitCondition(90_000) {
            metadataRow()?.takeIf { it.status == MetadataExtractionStatus.EXTRACTED }
        }
        assertEquals("ev-ph3-real", m.ocrEventId, "the metadata row was written by the pipeline's event")
        val md = m.metadata(mapper)!!
        assertEquals("ACME LEGAL LIMITED", md.companyName, "companyName from the REAL extracted text")
        assertEquals("HODGES & FERRIS LLP", md.clientName)
        assertEquals("12342.50", md.totalAmount)
        assertEquals("2026-03-15", md.documentDate)
        assertEquals("GB123456789", md.vatNumber)
        assertEquals("GBP", md.currency)
        assertEquals("REF-P3-2026", md.clientReferenceNumber)
        assertEquals("Q1", md.taxPeriod)
        assertEquals("2025-2026", md.financialYear, "FY 2025-26 normalised to start-end form")
        assertTrue(
            md.businessAddress.orEmpty().contains("1200 HARBOR STREET"),
            "the address block was captured from the extracted text"
        )
        // §4 "use null for unavailable values": the fixture carries no
        // registration number / phone / email → those fields stay null,
        // never invented.
        assertEquals(null, md.companyRegistrationNumber, "a missing value stays null, not invented")
        assertEquals(emptyList(), md.phones)

        // Provenance: the event carried the OCR stage's real numbers.
        val prov = m.provenance(mapper)
        assertEquals("hybrid-ocr", prov.provider)
        assertEquals(1, prov.pages)

        // §5 "required events are published": the METADATA_EXTRACTED
        // pointer followed on the wire with a COMPLETE (EXTRACTED) status.
        val pointer = pollMetadataPointer("ev-ph3-real")
        assertNotNull(pointer, "a METADATA_EXTRACTED pointer event was published for the real extraction")
        assertEquals(MetadataExtractionStatus.EXTRACTED.name, pointer.status)
        assertEquals("ACME LEGAL LIMITED", pointer.companyName, "the pointer carries the extracted value")
    }

    /** Bounded poll of the embedded broker for this event's pointer event. */
    private fun pollMetadataPointer(key: String): MetadataExtractedEvent? {
        val configs = java.util.Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString())
            put(ConsumerConfig.GROUP_ID_CONFIG, "ptr-${System.nanoTime()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
        }
        val consumer = KafkaConsumer<String, String>(configs)
        return try {
            consumer.subscribe(listOf(TestData.METADATA_TOPIC))
            var found: MetadataExtractedEvent? = null
            var deadline = System.currentTimeMillis() + 15_000
            while (found == null && System.currentTimeMillis() < deadline) {
                for (rec in consumer.poll(Duration.ofSeconds(1))) {
                    if (rec.key() == key) {
                        found = mapper.readValue(rec.value(), MetadataExtractedEvent::class.java)
                    }
                }
            }
            found
        } finally {
            consumer.close()
        }
    }
}

/** `Path.absolutePathString()` — a small helper (kotlin.io is not in this
 *  module's import set; one line, keeps the companion above readable). */
private fun Path.absolutePathString(): String = toFile().absolutePath
