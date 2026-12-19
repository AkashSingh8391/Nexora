package com.nexora.capture.filing

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.AutoFileDrainRunner
import com.nexora.capture.ConfidenceEvaluationService
import com.nexora.capture.ClassificationRecord
import com.nexora.capture.MalformedPayloadService
import com.nexora.capture.classification.ClassificationCategory
import com.nexora.capture.classification.ClassificationStatus
import com.nexora.capture.classification.DocumentType
import com.nexora.capture.classification.DocumentTypeClassifier.ClassificationResult
import com.nexora.capture.config.ConfidenceProperties
import com.nexora.capture.config.DocumentProcessingProperties
import com.nexora.capture.correction.CorrectionService
import com.nexora.capture.confidence.ProcessingDecision
import com.nexora.capture.domain.DocumentMetadata
import com.nexora.capture.domain.ExtractionProvenance
import com.nexora.capture.domain.MetadataExtractionStatus
import com.nexora.capture.event.DocumentClassifiedEvent
import com.nexora.capture.matching.ClientMatchResult
import com.nexora.capture.matching.ClientMatchingStatus
import com.nexora.capture.matching.ClientRecord
import com.nexora.capture.review.ReviewAuditRecorder
import com.nexora.capture.support.TestData
import com.nexora.capture.store.DocumentClassificationStore
import com.nexora.capture.store.DocumentConfidenceStore
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.capture.store.DocumentReviewQueueStore
import com.nexora.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * The V10 auto-file lane against a real (H2) DB:
 *
 *  1. [FilingService.fileAutoProcessed] — the §7 "high-confidence items file
 *     automatically" placement, driven from the pipeline's OWN stored rows
 *     (classification + confidence + metadata), fail-closed on every
 *     undeterminable destination (never a guess, §12).
 *  2. [AutoFileDrainRunner] — the cross-tenant recovery claims (portable
 *     SQL on H2; the V10 SECURITY DEFINER functions on PostgreSQL): the
 *     auto-file tick places unfiled AUTO-processed documents, the lost-event
 *     tick re-scores classified documents that never got a confidence row
 *     (the live 2026-12-10 case: an UNMATCHED row that never reached the
 *     review queue because its Kafka event was lost).
 *  3. The [ConfidenceEvaluationService] main-line hook: an AUTO-processed
 *     document is placed immediately when the business-approval gate
 *     (`filing.auto-file-enabled`) is ON, and NOT placed when it is OFF.
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class AutoFileLaneIntegrationTest {

    @Autowired private lateinit var filing: FilingService
    @Autowired private lateinit var correction: CorrectionService
    @Autowired private lateinit var classificationStore: DocumentClassificationStore
    @Autowired private lateinit var confidenceStore: DocumentConfidenceStore
    @Autowired private lateinit var metadataStore: DocumentMetadataStore
    @Autowired private lateinit var reviewQueue: DocumentReviewQueueStore
    @Autowired private lateinit var audit: ReviewAuditRecorder
    @Autowired private lateinit var malformed: MalformedPayloadService
    @Autowired private lateinit var confidenceService: ConfidenceEvaluationService
    @Autowired private lateinit var objectMapper: ObjectMapper
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var filingStore: FilingStore
    @Autowired private lateinit var nJdbc: org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

    private val tenant = TestData.TENANT
    private val firm = TestData.FIRM

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_file_grants")
        jdbc.update("DELETE FROM tenant_common.work_group_members")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")
    }

    @AfterEach
    fun tearDown() {
        // Wipe the pipeline tables THIS class seeds so no residue leaks into
        // sibling @SpringBootTest(test) classes (they all share ONE in-memory
        // H2 DB and a few of their @BeforeEach blocks do not clear
        // document_metadata / document_confidence — a leftover financialYear
        // would turn their "no year → EXCEPTION" tests into unexpected FILIED).
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.folders")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.clients")
        jdbc.update("DELETE FROM tenant_common.files")
        TenantContext.clear()
    }

    // ── seeding ───────────────────────────────────────────────────────────

    private fun seedDocument(documentId: String, t: String = tenant, f: String = firm) {
        jdbc.update(
            "INSERT INTO tenant_common.files (id, tenant_id, firm_id, storage_key, original_name, deleted_at) " +
                "VALUES (?, ?, ?, ?, ?, NULL)",
            documentId, t, f, "$t/$f/$documentId-report.pdf", "report.pdf"
        )
    }

    private fun seedClient(clientId: String, t: String = tenant, f: String = firm) {
        jdbc.update(
            "INSERT INTO tenant_common.clients (id, tenant_id, firm_id, name, emails, postcode, metadata) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            clientId, t, f, "ABC Limited", "{'a@b.co'}", "W1A 1AA", "{}"
        )
    }

    private fun seedDedicatedFile(clientId: String, fileId: String, t: String = tenant, f: String = firm) {
        jdbc.update(
            "INSERT INTO tenant_common.client_files " +
                "(id, tenant_id, firm_id, client_id, matter_ref, name, status) " +
                "VALUES (?, ?, ?, ?, 'DEFAULT', ?, 'ACTIVE')",
            fileId, t, f, clientId, "Default File"
        )
    }

    /** A full, parseable classification row (the matcher's stored result). */
    private fun seedClassification(
        documentId: String, t: String = tenant, f: String = firm,
        matchedClientId: String?,
        matchingStatus: String = if (matchedClientId != null) "MATCHED" else "UNMATCHED",
        category: String? = "SOURCE_FINANCIAL_RECORDS"
    ) {
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, document_type, category, " +
                " classification_status, classification_confidence, matching_status, matched_client_id, " +
                " matching_confidence, result, processed_at) " +
                "VALUES (?, ?, ?, ?, 'evt-lane', 'INVOICE', ?, 'CLASSIFIED', 0.98, ?, ?, 0.99, '{}', NOW())",
            UUID.randomUUID().toString(), t, f, documentId, category, matchingStatus, matchedClientId
        )
    }

    private fun seedConfidence(documentId: String, decision: String, t: String = tenant, f: String = firm) {
        jdbc.update(
            "INSERT INTO tenant_common.document_confidence " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, decision, " +
                " classification_confidence, matching_confidence, result, processed_at) " +
                "VALUES (?, ?, ?, ?, 'evt-lane', ?, 0.98, 0.99, '{}', NOW())",
            UUID.randomUUID().toString(), t, f, documentId, decision
        )
    }

    private fun seedMetadata(documentId: String, metadataJson: String = "{}", t: String = tenant, f: String = firm) {
        jdbc.update(
            "INSERT INTO tenant_common.document_metadata " +
                "(id, tenant_id, firm_id, document_id, document_version, ocr_event_id, status, " +
                " metadata, provenance, extracted_at) " +
                "VALUES (?, ?, ?, ?, 1, 'evt-lane', 'EXTRACTED', ?, '{}', NOW())",
            UUID.randomUUID().toString(), t, f, documentId, metadataJson
        )
    }

    private fun seedUserRole(userId: String, roleId: String, perms: String) {
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?, ?, 'R', ?, TRUE)",
            roleId, firm, perms
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?, ?, ?, ?, 'ACTIVE')",
            userId, tenant, firm, "u-$userId@t.test"
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId
        )
    }

    /** A parseable classification RESULT (the matcher's full record JSON) —
     *  the lost-event drain re-scores from the stored row, so the row must
     *  carry a record the confidence stage can read back (§"event is the
     *  trigger, the DB row is the source of truth"). */
    private fun seedClassificationRecord(
        documentId: String, matchStatus: String, matchedClientId: String?,
        t: String = tenant, f: String = firm
    ) {
        val record = ClassificationRecord(
            documentId = documentId,
            classification = ClassificationResult(
                documentType = DocumentType.INVOICE,
                category = ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
                status = ClassificationStatus.CLASSIFIED,
                confidence = 0.98,
                reasons = listOf("TYPE_RULE_MATCHED: INVOICE")
            ),
            clientMatching = ClientMatchResult(
                status = ClientMatchingStatus.valueOf(matchStatus),
                candidate = matchedClientId?.let {
                    ClientRecord(it, "ABC Limited", null, "W1A 1AA", listOf("accounts@abc.co.uk"), null, null)
                },
                candidates = matchedClientId?.let {
                    listOf(ClientRecord(it, "ABC Limited", null, "W1A 1AA", emptyList(), null, null))
                } ?: emptyList(),
                matchedFields = listOf("companyName"),
                confidence = if (matchedClientId != null) 0.99 else 0.0,
                reasons = listOf(if (matchedClientId != null) "EXACT_MATCH: companyName" else "NO_CLIENT_MATCH: no reliable client match")
            ),
            clientName = if (matchedClientId != null) "ABC Limited" else null,
            version = 1
        )
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, document_type, category, " +
                " classification_status, classification_confidence, matching_status, matched_client_id, " +
                " matching_confidence, result, processed_at) " +
                "VALUES (?, ?, ?, ?, 'evt-drain', 'INVOICE', 'SOURCE_FINANCIAL_RECORDS', 'CLASSIFIED', 0.98, ?, ?, 0.99, ?, NOW())",
            UUID.randomUUID().toString(), t, f, documentId, matchStatus,
            matchedClientId, objectMapper.writeValueAsString(record)
        )
    }

    private fun seedFailedFiling(documentId: String, attempts: Int) {
        jdbc.update(
            "INSERT INTO tenant_common.document_filing " +
                "(id, tenant_id, firm_id, document_id, client_id, status, method, attempts, last_error) " +
                "VALUES (?, ?, ?, ?, ?, 'FAILED', 'AUTO', ?, 'seeded')",
            UUID.randomUUID().toString(), tenant, firm, documentId, TestData.CLIENT_A, attempts
        )
    }

    /** The complete auto-file happy-path seed: files + client + file + rows. */
    private fun seedLane(documentId: String, t: String = tenant, f: String = firm, clientId: String = TestData.CLIENT_A, fileId: String = TestData.CLIENT_FILE) {
        seedDocument(documentId, t, f)
        seedClient(clientId, t, f)
        seedDedicatedFile(clientId, fileId, t, f)
        seedClassification(documentId, t, f, matchedClientId = clientId)
        seedConfidence(documentId, "AUTO_PROCESS", t, f)
        seedMetadata(documentId, """{"financialYear":"2024/25"}""", t, f)
    }

    private fun runner(autoFileGate: Boolean, unscoredGate: Boolean) = AutoFileDrainRunner(
        confidenceStore, classificationStore, filing, confidenceService,
        DocumentProcessingProperties(autoFileDrainEnabled = autoFileGate, unscoredDrainEnabled = unscoredGate)
    )

    /** Binds + clears the tenant context around a store read (the stores are tenant-scoped). */
    private fun <T> inTenant(block: () -> T): T =
        TenantContext.set(tenant, firm).let {
            try { block() } finally { TenantContext.clear() }
        }

    private fun filingRow(documentId: String) = filing.location(tenant, firm, documentId)

    private fun filingStatus(documentId: String): String? =
        jdbc.queryForMap(
            "SELECT status AS s, method AS m FROM tenant_common.document_filing WHERE document_id = ?",
            documentId
        )["s"] as String?

    private fun auditCount(action: String): Int =
        (jdbc.queryForMap("SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = ?", action)["n"] as Number).toInt()

    // ── 1. the lane: happy path ───────────────────────────────────────────

    @Test
    fun `an auto-processed document is placed into its client file year and category folders`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")

        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)

        assertEquals(FilingStatus.FILIED, outcome.status)
        assertEquals("FY 2024/25/Source Financial Records/Invoices", outcome.finalFolderPath)

        val row = filingRow(TestData.DOC)!!
        assertEquals(TestData.CLIENT_A, row.clientId)
        assertEquals("2024/25", row.financialYear)
        assertEquals(FilingMethod.AUTO, row.method)

        // The document row points at the destination (a MOVE, not a copy):
        val clientFile = jdbc.queryForObject(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )
        assertEquals(TestData.CLIENT_FILE, clientFile)
        val folder = jdbc.queryForObject(
            "SELECT folder_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )
        assertEquals(outcome.finalFolderId, folder)

        assertEquals(1, auditCount("document_filing.completed"), "the placement is sealed into the audit chain")
    }

    @Test
    fun `re-driving a FILIED auto-processed document is a no-op with a single record`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")

        val first = filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        val second = filing.fileAutoProcessed(tenant, firm, TestData.DOC)

        assertEquals(FilingStatus.FILIED, first.status)
        assertEquals("already filed (no-op)", second.reason)
        assertEquals(first.finalFolderId, second.finalFolderId)
        assertEquals(1, (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_filing WHERE document_id = ?", TestData.DOC
        )["n"] as Number).toInt())
        assertEquals(1, auditCount("document_filing.completed"))
    }

    // ── 2. fail-closed: the lane's INPUT gates ────────────────────────────

    @Test
    fun `a document with no confidence row cannot enter the auto-file lane`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        // No confidence row:

        val ex = org.junit.jupiter.api.Assertions.assertThrows(FilingSourceException::class.java) {
            filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        }
        assertTrue(ex.message!!.contains("no AUTO_PROCESS"))
        assertNull(filingRow(TestData.DOC), "no filing record for a document that was never auto-processed")
    }

    @Test
    fun `a non-auto-processed document is refused by the auto-file lane`() {
        seedDocument(TestData.DOC)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "REVIEW_REQUIRED")

        val ex = org.junit.jupiter.api.Assertions.assertThrows(FilingSourceException::class.java) {
            filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        }
        assertTrue(ex.message!!.contains("no AUTO_PROCESS"))
        assertNull(filingRow(TestData.DOC), "the review-queue lane owns REVIEW_REQUIRED documents")
    }

    // ── 3. fail-closed: undeterminable destinations (never a guess) ──────

    @Test
    fun `an auto-processed document with no matched client fails filing`() {
        seedDocument(TestData.DOC)
        seedClassification(TestData.DOC, matchedClientId = null) // UNMATCHED
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")

        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)

        assertEquals(FilingStatus.FAILED, outcome.status)
        assertTrue(outcome.reason!!.contains("no matched client"))
        assertEquals("FAILED", filingStatus(TestData.DOC))
        assertEquals(1, auditCount("document_filing.failed"))
    }

    @Test
    fun `an auto-processed document whose matched client is unknown fails closed`() {
        // The matched client id has NO clients row in this firm — the
        // dedicated-file lookup fails closed to null (never guessed, §12).
        seedDocument(TestData.DOC)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")

        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)

        assertEquals(FilingStatus.EXCEPTION, outcome.status)
        assertTrue(outcome.reason!!.contains("no dedicated client file"))
        assertEquals("EXCEPTION", filingStatus(TestData.DOC))
    }

    @Test
    fun `an auto-processed document with no financial year returns to exception`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        // No metadata row → no extracted year, no correction:
        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)

        assertEquals(FilingStatus.EXCEPTION, outcome.status)
        assertTrue(outcome.reason!!.contains("financial year is unavailable"))
        assertEquals("Source Financial Records/Invoices", outcome.finalFolderPath)
    }

    @Test
    fun `supplying the missing financial year via a correction lets the re-drive succeed`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, "{}") // no year extracted
        assertEquals(FilingStatus.EXCEPTION, filing.fileAutoProcessed(tenant, firm, TestData.DOC).status)

        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")
        correction.correctMetadata(
            tenant, firm, TestData.DOC, "financialYear", "2023/24", "confirmed the year", TestData.USER_STAFF
        )

        val retry = filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        assertEquals(FilingStatus.FILIED, retry.status)
        assertEquals("FY 2023/24/Source Financial Records/Invoices", retry.finalFolderPath)
        assertEquals(1, (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_filing WHERE document_id = ?", TestData.DOC
        )["n"] as Number).toInt(), "still one filing record after the retry")
    }

    @Test
    fun `a correction always wins over the extracted financial year`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")
        correction.correctMetadata(
            tenant, firm, TestData.DOC, "financialYear", "2023/24", "extraction error", TestData.USER_STAFF
        )

        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        assertEquals(FilingStatus.FILIED, outcome.status)
        assertEquals("FY 2023/24/Source Financial Records/Invoices", outcome.finalFolderPath, "the correction wins (§2.B)")
    }

    @Test
    fun `an auto-processed document derives its known category from the supported type`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A, category = null)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")

        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        assertEquals(FilingStatus.FILIED, outcome.status)
        assertEquals("FY 2024/25/Source Financial Records/Invoices", outcome.finalFolderPath)
    }

    @Test
    fun `an auto-processed document whose files row is missing fails closed`() {
        // The confidence/classification rows exist but the live files row is
        // gone (deleted / never captured in this firm): the move affects 0 rows.
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, """{"financialYear":"2024/25"}""")

        val outcome = filing.fileAutoProcessed(tenant, firm, TestData.DOC)
        assertEquals(FilingStatus.FAILED, outcome.status)
        assertTrue(outcome.reason!!.contains("not found / not owned"))
    }

    // ── 4. the auto-file drain (recovery for lost events / crashes) ──────

    @Test
    fun `the auto-file drain claims and files an unfiled auto-processed document`() {
        seedLane(TestData.DOC) // everything in place, but nothing was ever filed

        assertEquals(1, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce())
        assertEquals(FilingStatus.FILIED, filingRow(TestData.DOC)!!.status)

        // A second tick finds nothing new (the FILIED record is excluded from the claim):
        assertEquals(0, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce())
    }

    @Test
    fun `legacy missing-year auto failure is rearmed and moved to the matched file`() {
        seedLane(TestData.DOC)
        seedFailedFiling(TestData.DOC, attempts = 3)
        jdbc.update(
            "UPDATE tenant_common.document_filing SET status = 'EXCEPTION', method = 'AUTO', last_error = ? WHERE document_id = ?",
            "financial year not determinable (no extraction, no correction) - destination undeterminable", TestData.DOC
        )
        val recovery = requireNotNull(javaClass.getResource("/db/migration/V13__rearm_unplaced_auto_matches.sql"))
        jdbc.execute(recovery.readText())
        assertEquals(1, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce())
        assertEquals(TestData.CLIENT_FILE, jdbc.queryForObject(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ?", String::class.java, TestData.DOC
        ))
    }

    @Test
    fun `the auto-file drain is a no-op while its gate is off`() {
        seedLane(TestData.DOC)

        assertEquals(0, runner(autoFileGate = false, unscoredGate = false).runAutoFileDrainOnce())
        assertNull(filingRow(TestData.DOC), "nothing is placed while the drain gate is off")
    }

    @Test
    fun `the drain leaves an exhausted FAILED record for a human`() {
        // A different (unfiled) document claims the lane first — this one's
        // FAILED record has already hit the attempt bound, so the claim's
        // `attempts < maxAttempts` rule excludes it and a human must pick it up.
        seedLane(TestData.DOC)
        seedLane(
            TestData.OTHER_DOC, clientId = TestData.CLIENT_B,
            fileId = "78888888-8888-8888-8888-888888888888"
        )
        seedFailedFiling(TestData.OTHER_DOC, attempts = 3) // the default bound (maxAttempts = 3)

        assertEquals(1, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce(),
            "only the unfiled document is claimed this tick")
        assertEquals(FilingStatus.FILIED, filingRow(TestData.DOC)!!.status)
        assertEquals("FAILED", filingStatus(TestData.OTHER_DOC), "the exhausted record is left untouched")
    }

    @Test
    fun `the drain files across tenants, binding and clearing the context per row`() {
        seedLane(TestData.DOC, tenant, firm, TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedLane(TestData.OTHER_DOC, TestData.OTHER_TENANT, TestData.OTHER_FIRM, TestData.CLIENT_B, "76666666-6666-6666-6666-666666666666")

        val placed = runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce()

        assertEquals(2, placed, "one row per tenant is claimed — cross-tenant, tenant-LESS claim")
        assertEquals(FilingStatus.FILIED, filingRow(TestData.DOC)!!.status)
        assertNotNull(
            jdbc.queryForMap(
                "SELECT status AS s FROM tenant_common.document_filing WHERE document_id = ?", TestData.OTHER_DOC
            )
        )
        assertEquals(
            "FILIED",
            jdbc.queryForMap(
                "SELECT status AS s FROM tenant_common.document_filing WHERE document_id = ?", TestData.OTHER_DOC
            )["s"]
        )
        assertNull(TenantContext.tenantId(), "the scheduler thread is left clean after the tick")
        assertNull(TenantContext.firmId())
    }

    // ── 5. the lost-event drain (the live 19152d14 case) ─────────────────

    @Test
    fun `the lost-event drain re-scores an unscored classified document into the review queue`() {
        // The exact live anomaly (19152d14): a UNMATCHED classification row with NO
        // confidence row and NO queue item (its DOCUMENT_CLASSIFIED event was lost).
        seedDocument(TestData.DOC)
        seedClassificationRecord(TestData.DOC, "UNMATCHED", null) // UNMATCHED, no confidence row
        // No confidence row, no queue row by construction.

        assertEquals(1, runner(autoFileGate = false, unscoredGate = true).runUnscoredDrainOnce())

        val conf = inTenant { confidenceStore.byDocument(TestData.DOC, tenant, firm) }
        assertNotNull(conf, "the re-scored document now has its confidence row")
        assertEquals("UNMATCHED", conf!!.decision)

        val queue = inTenant { reviewQueue.byDocument(TestData.DOC, tenant, firm) }
        assertNotNull(queue, "the uncertain document REACHED the review queue (a human can act on it)")
        assertEquals(com.nexora.capture.review.ReviewStatus.PENDING, queue!!.status)

        // A second tick finds nothing unscored anymore:
        assertEquals(0, runner(autoFileGate = false, unscoredGate = true).runUnscoredDrainOnce())
    }

    @Test
    fun `the lost-event drain is a no-op while its gate is off`() {
        seedDocument(TestData.DOC)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A) // unscored, but the gate is off

        assertEquals(0, runner(autoFileGate = false, unscoredGate = false).runUnscoredDrainOnce())
        assertNull(
            inTenant { confidenceStore.byDocument(TestData.DOC, tenant, firm) },
            "no re-scoring happens while the drain gate is off"
        )
    }

    // ── 6. the main-line hook (ConfidenceEvaluationService → auto-file) ──

    private fun seedHookDocument(
        classificationConfidence: Double = 0.98,
        matchingConfidence: Double = 0.99,
        ocrQuality: Double = 0.90,
        sparseMetadata: Boolean = false
    ) {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        val record = ClassificationRecord(
            documentId = TestData.DOC,
            classification = ClassificationResult(
                documentType = DocumentType.BANK_STATEMENT,
                category = ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
                status = ClassificationStatus.CLASSIFIED,
                confidence = classificationConfidence,
                reasons = listOf("TYPE_RULE_MATCHED: BANK_STATEMENT")
            ),
            clientMatching = ClientMatchResult(
                status = ClientMatchingStatus.MATCHED,
                candidate = ClientRecord(TestData.CLIENT_A, "ABC Limited", null, "W1A 1AA", listOf("accounts@abc.co.uk"), null, null),
                candidates = listOf(ClientRecord(TestData.CLIENT_A, "ABC Limited", null, "W1A 1AA", emptyList(), null, null)),
                matchedFields = listOf("companyName"),
                confidence = matchingConfidence,
                reasons = listOf("EXACT_MATCH: companyName")
            ),
            clientName = "ABC Limited",
            version = 1
        )
        jdbc.update(
            "INSERT INTO tenant_common.document_classification " +
                "(id, tenant_id, firm_id, document_id, ocr_event_id, document_type, category, " +
                " classification_status, classification_confidence, matching_status, matched_client_id, " +
                " matching_confidence, result, processed_at) " +
                "VALUES (?, ?, ?, ?, 'evt-hook', 'BANK_STATEMENT', 'SOURCE_FINANCIAL_RECORDS', " +
                "'CLASSIFIED', ?, 'MATCHED', ?, ?, ?, NOW())",
            UUID.randomUUID().toString(), tenant, firm, TestData.DOC,
            classificationConfidence, TestData.CLIENT_A, matchingConfidence,
            objectMapper.writeValueAsString(record)
        )
        val meta = if (sparseMetadata) {
            // The match-dominant rule's advisory case: a thin extraction
            // (1/7 key fields, no financial year, no conflict) that the
            // classic all-gates posture would have vetoed (METADATA_INCOMPLETE).
            DocumentMetadata(companyName = "ABC Limited")
        } else {
            DocumentMetadata(
                companyName = "ABC Limited", clientName = "ABC Limited",
                companyRegistrationNumber = "000456789", clientReferenceNumber = "REF-1",
                postcodes = listOf("W1A 1AA"), emails = listOf("accounts@abc.co.uk"),
                documentDate = "2026-01-15", financialYear = "2024/25",
                flags = emptyList()
            )
        }
        val prov = ExtractionProvenance(provider = "wire-test", pages = 1, confidence = ocrQuality, source = "event")
        jdbc.update(
            "INSERT INTO tenant_common.document_metadata " +
                "(id, tenant_id, firm_id, document_id, document_version, ocr_event_id, status, " +
                " metadata, provenance, extracted_at) " +
                "VALUES (?, ?, ?, ?, 1, 'evt-hook', 'EXTRACTED', ?, ?, NOW())",
            UUID.randomUUID().toString(), tenant, firm, TestData.DOC,
            objectMapper.writeValueAsString(meta), objectMapper.writeValueAsString(prov)
        )
    }

    private fun hookService(autoFileEnabled: Boolean): ConfidenceEvaluationService =
        ConfidenceEvaluationService(
            classificationStore, metadataStore, confidenceStore, reviewQueue, audit,
            ConfidenceProperties(), objectMapper, DocumentProcessingProperties(),
            malformed, filing,
            FilingProperties(autoFileEnabled = autoFileEnabled)
        )

    private fun hookEvent(id: String) = DocumentClassifiedEvent(
        eventId = id,
        eventType = DocumentClassifiedEvent.EVENT_TYPE,
        tenantId = tenant,
        firmId = firm,
        documentId = TestData.DOC,
        classificationStatus = "CLASSIFIED",
        matchingStatus = "MATCHED"
    )

    @Test
    fun `an auto-processed document is placed immediately when the auto-file switch is on`() {
        seedHookDocument()

        val evaluation = hookService(autoFileEnabled = true).handle(hookEvent("hook-on"))
        assertEquals(com.nexora.capture.confidence.ProcessingDecision.AUTO_PROCESS, evaluation.decision)

        val row = filingRow(TestData.DOC)
        assertEquals(FilingStatus.FILIED, row!!.status, "the §7 main line: eligible high-confidence documents file automatically")
        assertEquals("FY 2024/25/Source Financial Records/Bank Statements", row.finalFolderPath)
        assertNull(
            TenantContext.set(tenant, firm).let { reviewQueue.byDocument(TestData.DOC, tenant, firm) }
                .also { TenantContext.clear() },
            "an AUTO-processed document skips the review queue"
        )
    }

    @Test
    fun `90 percent match and 50 percent classification automatically file at the passing boundary`() {
        seedHookDocument(classificationConfidence = 0.50, matchingConfidence = 0.90, ocrQuality = 0.70)

        val evaluation = hookService(autoFileEnabled = true).handle(hookEvent("hook-boundary-90"))
        assertEquals(com.nexora.capture.confidence.ProcessingDecision.AUTO_PROCESS, evaluation.decision)
        val row = filingRow(TestData.DOC)
        assertEquals(FilingStatus.FILIED, row!!.status)
        assertEquals("FY 2024/25/Source Financial Records/Bank Statements", row.finalFolderPath)
    }

    @Test
    fun `89 percent match remains in the General Inbox and Staff Review Queue`() {
        seedHookDocument(classificationConfidence = 0.50, matchingConfidence = 0.89, ocrQuality = 0.70)

        val evaluation = hookService(autoFileEnabled = true).handle(hookEvent("hook-boundary-89"))
        assertEquals(com.nexora.capture.confidence.ProcessingDecision.REVIEW_REQUIRED, evaluation.decision)
        assertNull(filingRow(TestData.DOC), "a failed match-confidence gate cannot create a filing record")
        val queue = TenantContext.set(tenant, firm).let {
            try { reviewQueue.byDocument(TestData.DOC, tenant, firm) } finally { TenantContext.clear() }
        }
        assertEquals(com.nexora.capture.review.ReviewStatus.PENDING, queue!!.status)
        val clientFileId = jdbc.queryForList(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ?",
            arrayOf(TestData.DOC), String::class.java
        ).singleOrNull()
        assertNull(clientFileId, "the document stays in the General Inbox until every gate passes")
    }

    @Test
    fun `an auto-processed document is NOT placed when the auto-file switch is off`() {
        seedHookDocument()

        val evaluation = hookService(autoFileEnabled = false).handle(hookEvent("hook-off"))
        assertEquals(com.nexora.capture.confidence.ProcessingDecision.AUTO_PROCESS, evaluation.decision, "the evaluation stands either way")

        assertNull(filingRow(TestData.DOC), "nothing is placed without the business-approval gate (task §7)")
    }

    @Test
    fun `a strong match with thin metadata auto files into taxonomy folders pending year`() {
        // The match-dominant rule: a 0.99 single-client match stands even
        // though the metadata is thin (completeness 1/7 < the 0.50 floor, no
        // financial year). The classic posture would have vetoed it
        // (METADATA_INCOMPLETE → REVIEW_REQUIRED → queue); now it places at
        // the matched client's category/type path with a retryable EXCEPTION.
        seedHookDocument(sparseMetadata = true)

        val evaluation = hookService(autoFileEnabled = true).handle(hookEvent("hook-sparse"))
        assertEquals(ProcessingDecision.AUTO_PROCESS, evaluation.decision,
            "match-dominant: thin metadata is advisory above the floor, not a veto")
        assertTrue(evaluation.reasons.any { it.contains("METADATA_INCOMPLETE") }, "the advisory reason is recorded")
        assertTrue(evaluation.reasons.any { it.contains("ADVISORY") })

        val row = filingRow(TestData.DOC)!!
        assertEquals(FilingStatus.EXCEPTION, row.status,
            "no determinable year → taxonomy placement without guessing a year")
        assertTrue(row.lastError!!.contains("financial year is unavailable"), "the reason is recorded")
        assertEquals("Source Financial Records/Bank Statements", row.finalFolderPath)

        // The document row MOVED into the matched client's dedicated file —
        // it belongs to that client, so it is under that client's folder now,
        // no longer in the General Inbox:
        val file = jdbc.queryForObject(
            "SELECT client_file_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
        )
        assertEquals(TestData.CLIENT_FILE, file, "the document is under the matched client's file")
        assertNotNull(
            jdbc.queryForObject(
            "SELECT folder_id FROM tenant_common.files WHERE id = ?", arrayOf(TestData.DOC), String::class.java
            ),
            "the document lands in the safe category/type path without a guessed year"
        )

        // Once the financial year is known (a staff correction — a human
        // decision, §2.B), the auto-file drain COMPLETES the template and the
        // document lands in its FY/category subfolder:
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")
        correction.correctMetadata(
            tenant, firm, TestData.DOC, "financialYear", "2024/25", "confirmed the year", TestData.USER_STAFF
        )
        assertEquals(1, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce())
        val completed = filingRow(TestData.DOC)!!
        assertEquals(FilingStatus.FILIED, completed.status,
            "the retryable EXCEPTION completed to the FY/category template once the year was corrected")
        assertEquals("FY 2024/25/Source Financial Records/Bank Statements", completed.finalFolderPath)
    }

    // ── Correction re-drive (P0: the EXCEPTION lane's recovery) ───────────

    /** The re-drive sweep: cross-tenant JDBC claim + filing store + audit. */
    private fun reDrive(enabled: Boolean = true) =
        com.nexora.capture.correction.CorrectionReDrive(
            nJdbc, filingStore, audit,
            com.nexora.capture.config.DocumentProcessingProperties(correctionReDriveEnabled = enabled)
        )

    @Test
    fun `an exhausted EXCEPTION record is re-armed by a correction and completed by the drain`() {
        // The parked-record shape: a strong match with a thin extraction
        // landed in the taxonomy path without a year (retryable EXCEPTION), and the drain's
        // 3-attempt bound has been EXHAUSTED (attempts = 3) — the auto-file
        // drain refuses to claim it anymore.
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, "{}") // no year extracted
        seedFailedFiling(TestData.DOC, attempts = 0)
        // Drive it to the exhausted EXCEPTION (3 attempts = the bound):
        repeat(3) { filing.fileAutoProcessed(tenant, firm, TestData.DOC) }
        val exhausted = filingRow(TestData.DOC)!!
        assertEquals(FilingStatus.EXCEPTION, exhausted.status)
        assertEquals(3, exhausted.attempts, "the retry bound (3) is exhausted")
        assertEquals(
            0, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce(),
            "the drain no longer claims an exhausted record (left for a human)"
        )

        // A staff correction supplies the missing year (§2.B) → the
        // correction re-drive re-arms the record → the V10 drain completes it.
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")
        correction.correctMetadata(
            tenant, firm, TestData.DOC, "financialYear", "2024/25", "confirmed the year", TestData.USER_STAFF
        )
        assertEquals(1, reDrive().runCorrectionReDriveOnce(),
            "the re-drive sweep re-arms exactly the correction-made-determinable record")
        val rearmed = filingRow(TestData.DOC)!!
        assertEquals(0, rearmed.attempts, "the attempt budget was reset")
        assertEquals(FilingStatus.EXCEPTION, rearmed.status, "the status is untouched — only the budget changed")

        assertEquals(1, runner(autoFileGate = true, unscoredGate = false).runAutoFileDrainOnce())
        val completed = filingRow(TestData.DOC)!!
        assertEquals(FilingStatus.FILIED, completed.status,
            "the correction + re-armed drain completed the FY/category template")
        assertEquals("FY 2024/25/Source Financial Records/Invoices", completed.finalFolderPath)
        assertEquals(1, (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_filing WHERE document_id = ?", TestData.DOC
        )["n"] as Number).toInt(), "still one filing record after the re-drive")
    }

    @Test
    fun `the correction re-drive is a no-op for records without a newer correction and when its gate is off`() {
        seedDocument(TestData.DOC)
        seedClient(TestData.CLIENT_A)
        seedDedicatedFile(TestData.CLIENT_A, TestData.CLIENT_FILE)
        seedClassification(TestData.DOC, matchedClientId = TestData.CLIENT_A)
        seedConfidence(TestData.DOC, "AUTO_PROCESS")
        seedMetadata(TestData.DOC, "{}")
        seedFailedFiling(TestData.DOC, attempts = 3) // exhausted, but NO correction

        assertEquals(
            0, reDrive(enabled = false).runCorrectionReDriveOnce(),
            "the gate is OFF: nothing is re-armed"
        )
        assertEquals(
            0, reDrive(enabled = true).runCorrectionReDriveOnce(),
            "no correction newer than the record → nothing to re-arm"
        )
        assertEquals(
            3, jdbc.queryForObject(
                "SELECT attempts FROM tenant_common.document_filing WHERE document_id = ?",
                arrayOf(TestData.DOC), Int::class.java
            ),
            "the record is untouched (attempts still 3 — the drain bound is unchanged without a correction)"
        )
    }
}
