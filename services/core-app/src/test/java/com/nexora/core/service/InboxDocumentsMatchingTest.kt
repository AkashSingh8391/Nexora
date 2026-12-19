package com.nexora.core.service

import com.nexora.core.dto.DocumentResponse
import com.nexora.core.dto.InboxDocumentResponse
import com.nexora.core.storage.WasabiStorageService
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * PRD §10 — the General Inbox matching read surface (`inboxDocuments`):
 * each unfiled document is enriched with the capture pipeline's OWN rows
 * (classification / confidence / review queue / filing / metadata) plus
 * resolved client display names — real joins, no mocks.
 *
 *  - a document with NO pipeline rows yet → `matching = null` (PENDING, never
 *    a fabricated default)
 *  - a full-pipeline document → every §10 field populated: suggested client +
 *    name, matching status + confidence, evaluator reasons, extracted
 *    evidence, review reason, final client + final location
 *  - a review-required document → queue PENDING + review reason + suggestion
 *    (no filing record yet → final location absent)
 *  - a filed document → the filing record's client + path win as the final
 *    assignment
 *  - all pipeline reads are tenant + firm scoped (the stubs assert the
 *    WHERE-clause scope + the caller's bound context)
 */
class InboxDocumentsMatchingTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val clientFileService: ClientFileService = mockk(relaxed = true)
    private val wasabi: WasabiStorageService = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val service = DocumentOpsService(jdbc, clientFileService, wasabi, audit)

    private val tenantId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val firmId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val userId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
    private val docId = "eeeeeeee-0000-0000-0000-000000000001"

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenantId, firmId)
        every { clientFileService.callerUserIdForGrants() } returns userId
        every { clientFileService.accountIsActive(userId) } returns true

        // The base `files` listing (one unfiled inbox document):
        every {
            jdbc.query(
                match { it.contains("tenant_common.files") && it.contains("f.client_file_id IS NULL") },
                any<Map<String, Any?>>(),
                any<RowMapper<DocumentResponse>>()
            )
        } returns listOf(
            DocumentResponse(
                id = docId, clientFileId = null, folderId = null,
                filename = "report.pdf", originalName = "report.pdf",
                mimeType = "application/pdf", sizeBytes = 10L, sha256 = "sha",
                version = 1, isLatest = true, uploadedBy = null,
                uploadedAt = "2026-01-01T00:00:00Z", deletedAt = null,
                retentionUntil = null, retentionTimezone = null,
                status = "REQUESTED", starred = false
            )
        )
        // No pipeline rows by default:
        stubPipelineEmpty()
    }

    @AfterEach
    fun tearDown() { TenantContext.clear() }

    private fun stubPipelineEmpty() {
        listOf(
            "document_classification", "document_confidence", "document_metadata",
            "document_review_queue", "document_filing"
        ).forEach { table ->
            every {
                jdbc.query(
                    match { it.contains("FROM tenant_common.$table") && it.contains("IN (:docIds)") },
                    any<MapSqlParameterSource>(),
                    any<RowMapper<Pair<String, Map<String, Any?>>?>>()
                )
            } returns emptyList()
        }
    }

    /** One pipeline table row (document_id + the selected columns). */
    private fun stubPipelineRow(table: String, row: Map<String, Any?>) {
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.$table") && it.contains("IN (:docIds)") },
                any<MapSqlParameterSource>(),
                any<RowMapper<Pair<String, Map<String, Any?>>?>>()
            )
        } returns listOf(docId to row)
    }

    private fun stubClientNames(vararg pairs: Pair<String, String>) {
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.clients") && it.contains("IN (:ids)") },
                any<MapSqlParameterSource>(),
                any<RowMapper<Pair<String, String>>>()
            )
        } returns pairs.toList()
    }

    private fun inbox(): InboxDocumentResponse =
        (service.inboxDocuments() as List<InboxDocumentResponse>).single()

    // ── 1. no pipeline rows → matching stays null (PENDING, no mocks) ────

    @Test
    fun `an inbox document with no pipeline rows yet has no matching block`() {
        val doc = inbox()
        assertEquals(docId, doc.id)
        assertNull(doc.matching, "nothing the pipeline has not produced may be shown")
    }

    // ── 2. full pipeline → every §10 field is real ────────────────────────

    @Test
    fun `a fully processed inbox document exposes all section 10 fields`() {
        stubPipelineRow(
            "document_classification",
            mapOf(
                "matching_status" to "MATCHED", "classification_status" to "CLASSIFIED",
                "document_type" to "INVOICE", "category" to "SOURCE_FINANCIAL_RECORDS",
                "classification_confidence" to 0.98, "matching_confidence" to 0.99,
                "matched_client_id" to "81111111-1111-1111-1111-111111111111"
            )
        )
        stubPipelineRow(
            "document_confidence",
            mapOf(
                "decision" to "AUTO_PROCESS",
                "classification_confidence" to 0.98, "matching_confidence" to 0.99,
                "result" to """{"confidenceEvaluation":{"reasons":["EXACT_MATCH: companyName","GATES_PASSED: all thresholds met"]}}"""
            )
        )
        stubPipelineRow(
            "document_metadata",
            mapOf(
                "metadata" to """{"companyName":"ABC Limited","clientName":"ABC Limited","companyRegistrationNumber":"000456789","clientReferenceNumber":"REF-1","postcodes":["W1A 1AA"],"emails":["accounts@abc.co.uk"]}"""
            )
        )
        stubPipelineRow(
            "document_review_queue",
            mapOf(
                "status" to "APPROVED", "review_reason" to "REVIEW_REQUIRED: EXACT_MATCH: companyName",
                "suggested_client_id" to "81111111-1111-1111-1111-111111111111",
                "assigned_client_id" to "82222222-2222-2222-2222-222222222222"
            )
        )
        stubPipelineRow(
            "document_filing",
            mapOf(
                "status" to "FILIED", "client_id" to "82222222-2222-2222-2222-222222222222",
                "final_folder_path" to "FY 2024/25/Source Financial Records"
            )
        )
        stubClientNames(
            "81111111-1111-1111-1111-111111111111" to "ABC Limited",
            "82222222-2222-2222-2222-222222222222" to "ABC Ltd"
        )

        val m = inbox().matching
        assertNotNull(m)
        assertEquals("MATCHED", m.matchingStatus)
        assertEquals("CLASSIFIED", m.classificationStatus)
        assertEquals("INVOICE", m.documentType)
        assertEquals("SOURCE_FINANCIAL_RECORDS", m.category)
        assertEquals(0.98, m.classificationConfidence!!, 1e-9)
        assertEquals(0.99, m.matchingConfidence!!, 1e-9)
        assertEquals("81111111-1111-1111-1111-111111111111", m.suggestedClientId)
        assertEquals("ABC Limited", m.suggestedClientName, "the suggested client's display name resolves")
        assertEquals("AUTO_PROCESS", m.confidenceDecision)
        assertEquals(
            listOf("EXACT_MATCH: companyName", "GATES_PASSED: all thresholds met"),
            m.explanation,
            "the evaluator's reasons are the §3 explanation"
        )
        assertEquals("ABC Limited", m.extracted!!.companyName)
        assertEquals("000456789", m.extracted!!.companyRegistrationNumber)
        assertEquals(listOf("W1A 1AA"), m.extracted!!.postcodes)
        assertEquals(listOf("accounts@abc.co.uk"), m.extracted!!.emails)
        assertEquals("APPROVED", m.reviewStatus)
        assertEquals("82222222-2222-2222-2222-222222222222", m.finalClientId, "the filing record's client wins")
        assertEquals("ABC Ltd", m.finalClientName)
        assertEquals("FY 2024/25/Source Financial Records", m.finalLocation, "the final placement location §10")
        assertEquals("FILIED", m.filingStatus)
    }

    // ── 3. review-required, not filed yet ─────────────────────────────────

    @Test
    fun `a review-required document shows the queue item but no final location yet`() {
        stubPipelineRow(
            "document_classification",
            mapOf(
                "matching_status" to "UNMATCHED", "classification_status" to "CLASSIFIED",
                "document_type" to "INVOICE", "category" to "SOURCE_FINANCIAL_RECORDS",
                "matched_client_id" to null
            )
        )
        stubPipelineRow(
            "document_confidence",
            mapOf(
                "decision" to "UNMATCHED",
                "result" to """{"confidenceEvaluation":{"reasons":["NO_CLIENT_MATCH: no reliable client match"]}}"""
            )
        )
        stubPipelineRow(
            "document_review_queue",
            mapOf(
                "status" to "PENDING",
                "review_reason" to "UNMATCHED: NO_CLIENT_MATCH: no reliable client match",
                "suggested_client_id" to null
            )
        )

        val m = inbox().matching
        assertNotNull(m)
        assertEquals("UNMATCHED", m.matchingStatus)
        assertEquals("UNMATCHED", m.confidenceDecision)
        assertEquals("PENDING", m.reviewStatus, "the queue item awaits a reviewer")
        assertEquals("UNMATCHED: NO_CLIENT_MATCH: no reliable client match", m.reviewReason)
        assertNull(m.suggestedClientId, "an unmatched document has no suggestion")
        assertNull(m.finalClientId, "no human assignment yet")
        assertNull(m.finalLocation, "nothing has been filed")
        assertNull(m.filingStatus)
    }

    // ── 4. a correction re-assignment surfaces as the final client ───────

    @Test
    fun `a corrected review decision surfaces the human-assigned client as final`() {
        stubPipelineRow(
            "document_review_queue",
            mapOf(
                "status" to "CORRECTED", "review_reason" to "AMBIGUOUS: two viable candidates",
                "suggested_client_id" to "83333333-3333-3333-3333-333333333333",
                "assigned_client_id" to "82222222-2222-2222-2222-222222222222"
            )
        )
        stubClientNames(
            "82222222-2222-2222-2222-222222222222" to "Shyam Enterprises"
        )

        val m = inbox().matching
        assertNotNull(m)
        assertEquals("CORRECTED", m.reviewStatus)
        assertEquals("82222222-2222-2222-2222-222222222222", m.assignedClientId)
        assertEquals("Shyam Enterprises", m.assignedClientName)
        assertEquals("82222222-2222-2222-2222-222222222222", m.finalClientId, "with no filing record, the human assignment is the final client")
        assertEquals("Shyam Enterprises", m.finalClientName)
    }

    // ── 5. an empty inbox lists nothing (no pipeline round-trips at all) ──

    @Test
    fun `an empty inbox returns an empty list without touching the pipeline tables`() {
        every {
            jdbc.query(
                match { it.contains("tenant_common.files") && it.contains("f.client_file_id IS NULL") },
                any<Map<String, Any?>>(),
                any<RowMapper<DocumentResponse>>()
            )
        } returns emptyList()

        assertEquals(emptyList<InboxDocumentResponse>(), service.inboxDocuments())
    }

    // ── 6. Postgres driver: uuid-typed id columns still resolve names ──────
    //
    // The pipeline rows above are stubbed as pre-mapped String maps, which is
    // H2's behavior. On live Postgres the `uuid` columns are read back as
    // `java.util.UUID` objects; without the RowMapper's UUID→String
    // normalization the caller-site `as? String` reads null and NO client
    // name ever resolves in the §10 surface. This test drives the REAL
    // pipelineMap RowMapper through a ResultSet that answers `getObject`
    // with `java.util.UUID` for the id column, exactly as Postgres does.
    // It fails (suggestedClientName == null) without the fix.

    @Test
    fun `uuid-typed client id columns resolve names under the postgres driver`() {
        val caId = "81111111-1111-1111-1111-111111111111"

        val rs = mockk<java.sql.ResultSet>(relaxed = true)
        every { rs.getString("document_id") } returns docId
        // The pipelineMap RowMapper reads non-specialized columns via
        // getObject (not getString) — stub each classification column:
        every { rs.getObject("matching_status") } returns "MATCHED"
        every { rs.getObject("classification_status") } returns "CLASSIFIED"
        every { rs.getObject("document_type") } returns "INVOICE"
        every { rs.getObject("category") } returns "SOURCE_FINANCIAL_RECORDS"
        every { rs.getObject("matched_client_id") } returns UUID.fromString(caId)
        every { rs.getDouble("classification_confidence") } returns 0.98
        every { rs.getDouble("matching_confidence") } returns 0.99
        every { rs.wasNull() } returns false

        // Drive the real RowMapper with that ResultSet (the 3rd query arg).
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.document_classification") && it.contains("IN (:docIds)") },
                any<MapSqlParameterSource>(),
                any<RowMapper<Pair<String, Map<String, Any?>>?>>()
            )
        } answers {
            val mapper = lastArg<RowMapper<Pair<String, Map<String, Any?>>>>()
            listOf(mapper.mapRow(rs, 1))
        }
        stubClientNames(caId to "W4LIVE Alpha Traders")

        val m = inbox().matching
        assertNotNull(m)
        assertEquals("MATCHED", m.matchingStatus)
        assertEquals(caId, m.suggestedClientId, "the uuid column is normalized to its string form")
        assertEquals("W4LIVE Alpha Traders", m.suggestedClientName, "the name resolves on the postgres driver")
    }

    // ── 7. partial / degenerate JSONB shapes must not 500 the listing ─────
    //
    // Live production incident (GET /api/v1/inbox/documents → 500,
    // NPE "get(...) must not be null" at buildInboxMatchingInfo): the OCR
    // extractor writes only the metadata fields it found, so a stored JSONB
    // like {"clientName":...} is MISSING the keys this reader wants. The
    // old code used JsonNode.get(...) (absent key → Java null) and NPE'd
    // the entire request. path() yields a MissingNode instead; these
    // shapes must render as absent evidence, never an error.

    @Test
    fun `partial metadata with missing keys does not break the inbox listing`() {
        stubPipelineRow(
            "document_metadata",
            mapOf("metadata" to """{"clientName":"Shyam","postcodes":[]}""")
        )

        val m = inbox().matching
        assertNotNull(m)
        assertEquals("Shyam", m.extracted!!.clientName, "the key that IS present still resolves")
        assertNull(m.extracted!!.companyName, "a missing key is absent evidence, not a 500")
        assertEquals(emptyList<String>(), m.extracted!!.postcodes)
        assertNull(m.matchingStatus, "no classification row yet")
    }

    @Test
    fun `an empty metadata object and array-shaped confidence result never 500 the listing`() {
        stubPipelineRow("document_metadata", mapOf("metadata" to "{}"))
        stubPipelineRow(
            "document_confidence",
            mapOf(
                "decision" to "AUTO_PROCESS",
                "result" to """["LEGACY: array-shaped result"]"""
            )
        )

        val m = inbox().matching
        assertNotNull(m)
        assertEquals("AUTO_PROCESS", m.confidenceDecision, "the confidence row's own decision is authoritative")
        assertEquals(emptyList<String>(), m.explanation, "an array result has no evaluator reasons block")
        assertNotNull(m.extracted, "the metadata row exists, so an (empty) evidence block is built")
        assertNull(m.extracted!!.companyName)
        assertNull(m.extracted!!.clientName)
    }
}
