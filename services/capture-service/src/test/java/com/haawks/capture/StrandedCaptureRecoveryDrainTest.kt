package com.haawks.capture

import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.store.DocumentClassificationStore
import com.haawks.capture.store.DocumentConfidenceStore
import com.haawks.capture.store.DocumentMetadataStore
import com.haawks.capture.store.DocumentReviewQueueStore
import com.haawks.shared.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/**
 * V14 stranded-capture recovery lane, against a real (H2) database:
 *
 *  - an OCR-OFF strand (a `PROCESSED` job, no extraction result, no
 *    classification row) is re-driven through classification → confidence
 *    → a PENDING Staff Review Queue item;
 *  - a FAILED-OCR strand (a terminal-FAILED job carrying `last_error`) lands
 *    in the queue as PROCESSING_FAILED with the OCR failure surfaced in the
 *    queue item's `review_reason` — a CLEAR error message, not a silent
 *    strand in the General Inbox;
 *  - the claim stays bounded: in-flight (QUEUED) jobs, soft-deleted files,
 *    and already-classified documents are never re-driven;
 *  - a second tick claims nothing (idempotent — the classification row is
 *    the terminal marker, mirroring the unscored drain's posture).
 *
 * Runs the `test` profile: H2 (PostgreSQL mode, schema-h2.sql), no broker,
 * drains off (the drain stays reachable via its explicit entry point, so the
 * exact production code path is covered without a timer).
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class StrandedCaptureRecoveryDrainTest {

    @Autowired private lateinit var classificationStore: DocumentClassificationStore
    @Autowired private lateinit var metadataStore: DocumentMetadataStore
    @Autowired private lateinit var confidenceStore: DocumentConfidenceStore
    @Autowired private lateinit var reviewQueue: DocumentReviewQueueStore
    @Autowired private lateinit var classificationService: ClassificationMatchingService
    @Autowired private lateinit var confidenceService: ConfidenceEvaluationService
    @Autowired private lateinit var jdbc: JdbcTemplate

    // `by lazy`: the runner reads the Spring-injected lateinit fields, so it
    // must be constructed on first use (after injection), not at build time.
    private val runner by lazy {
        StrandedCaptureRecoveryDrainRunner(
            classificationStore,
            metadataStore,
            classificationService,
            confidenceService,
            DocumentProcessingProperties(strandedDrainEnabled = true, strandedDrainBatchSize = 20)
        )
    }

    private val tenant = "aaaa0001-0000-4000-8000-aaaa00000001"
    private val firm = "bbbb0001-0000-4000-8000-bbbb00000001"
    private val clientFile = "cccc0001-0000-4000-8000-cccc00000001"

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.document_confidence")
        jdbc.update("DELETE FROM tenant_common.document_classification")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.files")
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    /** Seed a live `files` row + a terminal pipeline job for one document. */
    private fun seedStrandedDocument(documentId: String, status: String, lastError: String?) {
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, client_file_id, storage_key, filename, mime_type, original_name, deleted_at) " +
                "VALUES (?,?,?,?,?,?,?,?,NULL)",
            documentId, tenant, firm, clientFile, "storage/$documentId", "doc.pdf", "application/pdf", "doc.pdf"
        )
        jdbc.update(
            "INSERT INTO tenant_common.document_processing_jobs " +
                "(id, event_id, tenant_id, firm_id, document_id, status, last_error) " +
                "VALUES (?,?,?,?,?,?,?)",
            UUID.randomUUID().toString(), "ev-$documentId", tenant, firm, documentId, status, lastError
        )
    }

    private fun queueRow(documentId: String): DocumentReviewQueueStore.QueueRow? {
        TenantContext.set(tenant, firm)
        return try {
            reviewQueue.byDocument(documentId, tenant, firm)
        } finally {
            TenantContext.clear()
        }
    }

    private fun confidenceDecision(documentId: String): String? {
        TenantContext.set(tenant, firm)
        return try {
            confidenceStore.byDocument(documentId, tenant, firm)?.decision
        } finally {
            TenantContext.clear()
        }
    }

    private fun classificationRow(documentId: String): DocumentClassificationStore.ClassificationRow? {
        TenantContext.set(tenant, firm)
        return try {
            classificationStore.byDocument(documentId, tenant, firm)
        } finally {
            TenantContext.clear()
        }
    }

    // ── 1. The OCR-off strand: PROCESSED job, no text → enqueued UNMATCHED ──

    @Test
    fun `an ocr-off stranded document is re-driven to a pending review-queue item`() {
        val doc = "dd000001-0000-4000-8000-000000000001"
        seedStrandedDocument(doc, "PROCESSED", lastError = null)

        val redriven = runner.runStrandedDrainOnce()

        assertEquals(1, redriven, "the tick re-drives the claimed document")
        assertEquals("UNCLASSIFIED", classificationRow(doc)?.classificationStatus, "no usable text ⇒ honest UNCLASSIFIED")
        assertEquals("UNMATCHED", classificationRow(doc)?.matchingStatus, "no extracted entities ⇒ UNMATCHED (no client invented)")
        assertEquals("UNMATCHED", confidenceDecision(doc), "the confidence stage routes it to a human")
        val queue = queueRow(doc)
        assertEquals("PENDING", queue?.status?.name, "the document now appears in the Staff Review Queue")
        assertTrue(
            queue?.reviewReason?.contains("UNMATCHED") == true,
            "the queue item states why review is required (got: ${queue?.reviewReason})"
        )

        // Idempotent: a second tick claims nothing (the classification row
        // now exists — the same terminal marker as the unscored drain).
        assertEquals(0, runner.runStrandedDrainOnce(), "already-classified documents are not re-claimed")
    }

    // ── 2. The FAILED-OCR strand: clear error message on the queue item ─────

    @Test
    fun `a failed-ocr stranded document surfaces the ocr failure on the review queue`() {
        val doc = "dd000002-0000-4000-8000-000000000002"
        seedStrandedDocument(doc, "FAILED", lastError = "OCR_FAILED: extraction produced no text (application/webm)")

        runner.runStrandedDrainOnce()

        // The failure is carried on a FAILED document_metadata row — the
        // confidence stage's designated upstream-error channel.
        TenantContext.set(tenant, firm)
        val meta = try {
            metadataStore.byDocument(doc, tenant, firm)
        } finally {
            TenantContext.clear()
        }
        assertEquals("FAILED", meta?.status?.name)
        assertTrue(meta?.errors?.contains("OCR_FAILED") == true, "the OCR failure reason is recorded: ${meta?.errors}")

        assertEquals("PROCESSING_FAILED", confidenceDecision(doc), "an upstream failure is a human-actionable queue decision")
        val queue = queueRow(doc)
        assertEquals("PENDING", queue?.status?.name)
        assertTrue(
            queue?.reviewReason?.contains("OCR_FAILED") == true &&
                queue?.reviewReason?.contains("STRANDED_CAPTURE") == true,
            "the queue item carries a clear, staff-visible error message (got: ${queue?.reviewReason})"
        )
    }

    // ── 3. The claim stays bounded ───────────────────────────────────────────

    @Test
    fun `in-flight queued jobs are not claimed by the drain`() {
        val doc = "dd000003-0000-4000-8000-000000000003"
        seedStrandedDocument(doc, "QUEUED", lastError = null)

        assertEquals(0, runner.runStrandedDrainOnce(), "a healthy in-flight worker owns the document")
        assertNull(classificationRow(doc), "no classification row was written for an in-flight job")
        assertNull(queueRow(doc), "and no queue item")
    }

    @Test
    fun `a soft-deleted file is not claimed by the drain`() {
        val doc = "dd000004-0000-4000-8000-000000000004"
        seedStrandedDocument(doc, "PROCESSED", lastError = null)
        jdbc.update(
            "UPDATE tenant_common.files SET deleted_at = NOW() WHERE id = ?", doc
        )

        assertEquals(0, runner.runStrandedDrainOnce(), "soft-deleted documents are not re-driven")
        assertNull(classificationRow(doc))
    }

    @Test
    fun `a file that never entered the pipeline is not claimed`() {
        val doc = "dd000005-0000-4000-8000-000000000005"
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, client_file_id, storage_key, filename, original_name) " +
                "VALUES (?,?,?,?,?,?,?)",
            doc, tenant, firm, clientFile, "storage/$doc", "doc.pdf", "doc.pdf"
        )

        assertEquals(0, runner.runStrandedDrainOnce(), "no job row ⇒ the document never entered the pipeline ⇒ not claimed")
        assertNull(classificationRow(doc))
    }

    @Test
    fun `an already-classified document is never re-driven`() {
        val doc = "dd000006-0000-4000-8000-000000000006"
        seedStrandedDocument(doc, "PROCESSED", lastError = null)
        runner.runStrandedDrainOnce()

        // A re-OCR that classified it later: the classification row stands,
        // the drain must not touch it again. (rowCount is tenant-scoped.)
        TenantContext.set(tenant, firm)
        val rows = try {
            classificationStore.rowCount(doc)
        } finally {
            TenantContext.clear()
        }
        assertEquals(1, rows, "a single classification row")
        assertEquals(0, runner.runStrandedDrainOnce(), "the tick is a no-op for classified documents")
    }
}
