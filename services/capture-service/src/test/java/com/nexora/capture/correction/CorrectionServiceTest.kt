package com.nexora.capture.correction

import com.nexora.capture.correction.CorrectionStore.CorrectionRow
import com.nexora.capture.support.TestData
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.capture.domain.MetadataExtractionStatus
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

/**
 * Staff metadata corrections (§10) against a real (H2) DB, driving
 * [CorrectionService] + [CorrectionStore] over `document_corrections`.
 *
 * §10 invariants exercised here:
 *  - The original extraction is NEVER overwritten: the correctable value
 *    lives in the append-only versioned log; the `document_metadata`
 *    snapshot stays byte-identical (§"preserve the original OCR/
 *    extraction and metadata").
 *  - A correction row carries original value, corrected value, field,
 *    staff id, timestamp and reason (§"record original value, corrected
 *    value, field, staff id, timestamp, reason").
 *  - No invented data: only known metadata fields are correctable; an
 *    empty value is rejected; a correction on a foreign document is
 *    refused (fail-closed).
 *  - Idempotent re-send: the same value does not create a second
 *    version; a different value is a NEW version (the chain is
 *    readable end-to-end: original → v1 → v2).
 */
@SpringBootTest(properties = ["spring.profiles.active=test"])
class CorrectionServiceTest {

    @Autowired private lateinit var service: CorrectionService
    @Autowired private lateinit var store: CorrectionStore
    @Autowired private lateinit var metadata: DocumentMetadataStore
    @Autowired private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_corrections")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM tenant_common.users")
        jdbc.update("DELETE FROM tenant_common.roles")
        jdbc.update("DELETE FROM tenant_common.user_roles")

        // Capability catalog for the D-010 gate: a write-cap staff user, a
        // wildcard admin, and a read-only user (list/view allowed, correct refused).
        seedUserRole(TestData.USER_ADMIN, TestData.ROLE_ADMIN, """["*"]""")
        seedUserRole(TestData.USER_STAFF, TestData.ROLE_STAFF, """["client_file:write"]""")
        seedUserRole(TestData.USER_READONLY, TestData.ROLE_READONLY, """["client_file:read"]""")
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    // ── seeding ───────────────────────────────────────────────────────────

    private fun seedUserRole(userId: String, roleId: String, perms: String, status: String = "ACTIVE") {
        jdbc.update(
            "INSERT INTO tenant_common.roles (id, firm_id, name, permissions, is_system) VALUES (?,?,?,?,?)",
            roleId, TestData.FIRM, "role-$roleId", perms, true
        )
        jdbc.update(
            "INSERT INTO tenant_common.users (id, tenant_id, firm_id, email, status) VALUES (?,?,?,?,?)",
            userId, TestData.TENANT, TestData.FIRM, "$userId@t.test", status
        )
        jdbc.update(
            "INSERT INTO tenant_common.user_roles (user_id, role_id) VALUES (?,?)",
            userId, roleId
        )
    }

    private fun seedDocument(documentId: String, metadataJson: String, originalName: String? = null) {
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            jdbc.update(
                "INSERT INTO tenant_common.files " +
                    "(id, tenant_id, firm_id, storage_key, original_name, deleted_at) " +
                    "VALUES (?, ?, ?, ?, ?, NULL)",
                documentId, TestData.TENANT, TestData.FIRM,
                "${TestData.TENANT}/${TestData.FIRM}/$documentId-x.pdf", originalName
            )
            metadata.upsertExtraction(
                documentId = documentId,
                tenantId = TestData.TENANT,
                firmId = TestData.FIRM,
                version = 1,
                clientFileId = null,
                ocrEventId = "evt-$documentId",
                status = MetadataExtractionStatus.EXTRACTED,
                errors = null,
                metadataJson = metadataJson,
                provenanceJson = "{}",
                textSha256 = TestData.FAKE_SHA
            )
        } finally {
            TenantContext.clear()
        }
    }

    // ── 1. a correction appends a versioned row, original untouched ──────

    @Test
    fun `a correction appends a versioned row and never overwrites the original extraction`() {
        seedDocument(TestData.DOC, """{"companyName":"ABC Limited","totalAmount":"1,200.00"}""", "statement.pdf")

        val row: CorrectionRow = service.correctMetadata(
            tenantId = TestData.TENANT, firmId = TestData.FIRM, documentId = TestData.DOC,
            field = "companyName", value = "ABC Ltd (Corrected)",
            reason = "OCR misread the company name", staffUserId = TestData.USER_STAFF
        )

        assertEquals(1, row.version)
        assertEquals("ABC Limited", row.originalValue, "the extractor's value is recorded as the original")
        assertEquals("ABC Ltd (Corrected)", row.correctedValue)
        assertEquals(TestData.USER_STAFF, row.correctedBy, "the acting staff id is on the row")
        assertEquals("OCR misread the company name", row.reason)
        assertNotNull(row.correctedAt, "the correction timestamp is recorded")

        // The source of record is untouched:
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        try {
            val snapshot = metadata.byDocument(TestData.DOC, TestData.TENANT, TestData.FIRM)!!
            assertEquals("""{"companyName":"ABC Limited","totalAmount":"1,200.00"}""", snapshot.metadataJson)
        } finally {
            TenantContext.clear()
        }

        // The effective value resolves to the correction (newest wins):
        assertEquals(
            "ABC Ltd (Corrected)",
            service.effectiveValue(TestData.TENANT, TestData.FIRM, TestData.DOC, "companyName")
        )
    }

    // ── 2. re-correcting the same field is a NEW version ─────────────────

    @Test
    fun `re-correcting a field appends the next version and the chain is readable`() {
        seedDocument(TestData.DOC, """{"companyName":"ABC Limited"}""")

        service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
            "companyName", "ABC Ltd", "first fix", TestData.USER_STAFF)
        val v2 = service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
            "companyName", "ABC Trading Limited", "second fix", TestData.USER_ADMIN)

        assertEquals(2, v2.version)
        assertEquals("ABC Ltd", v2.originalValue, "the v1 correction is v2's original (the chain reads end-to-end)")

        val history = service.history(TestData.TENANT, TestData.FIRM, TestData.DOC)
        assertEquals(2, history.size)
        assertEquals(listOf(2, 1), history.map { it.version }, "newest first")
        assertEquals("ABC Limited", history.first { it.version == 1 }.originalValue)
        assertEquals("ABC Trading Limited", service.effectiveValue(TestData.TENANT, TestData.FIRM, TestData.DOC, "companyName"))
    }

    // ── 3. idempotent re-send ─────────────────────────────────────────────

    @Test
    fun `re-sending the same correction value is a no-op (no duplicate version)`() {
        seedDocument(TestData.DOC, """{"companyName":"ABC Limited"}""")
        val v1 = service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
            "companyName", "ABC Ltd", "reason", TestData.USER_STAFF)
        val resent = service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
            "companyName", "ABC Ltd", "resend", TestData.USER_STAFF)

        assertEquals(v1, resent, "the existing latest row is returned, no new row for an unchanged value")
        assertEquals(1, service.history(TestData.TENANT, TestData.FIRM, TestData.DOC).size)
    }

    // ── 4. a correction can ADD an absent field (original = null) ───────

    @Test
    fun `a correction adds an absent field with an honest null original`() {
        seedDocument(TestData.DOC, """{"companyName":"ABC Limited"}""")
        val row = service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
            "financialYear", "2024/25", "year missing from extraction", TestData.USER_STAFF)

        assertNull(row.originalValue, "absent field → the original is recorded as null, not invented")
        assertEquals("2024/25", row.correctedValue)
        assertEquals("2024/25", service.effectiveValue(TestData.TENANT, TestData.FIRM, TestData.DOC, "financialYear"))
    }

    // ── 5. effective value falls back to the extractor's value ───────────

    @Test
    fun `the effective value of an uncorrected field is the extracted value`() {
        seedDocument(TestData.DOC, """{"totalAmount":"1,200.00"}""")
        assertEquals("1,200.00", service.effectiveValue(TestData.TENANT, TestData.FIRM, TestData.DOC, "totalAmount"))
        assertNull(service.effectiveValue(TestData.TENANT, TestData.FIRM, TestData.DOC, "vatNumber"))
    }

    // ── 6. no invented fields / no empty values / foreign document ──────

    @Test
    fun `an unknown metadata field is rejected`() {
        seedDocument(TestData.DOC, """{}""")
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
                "notARealField", "x", null, TestData.USER_STAFF)
        }
        assertTrue(ex.message!!.contains("not a correctable"))
    }

    @Test
    fun `an empty correction value is rejected (a correction records data, it does not erase it)`() {
        seedDocument(TestData.DOC, """{}""")
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
                "companyName", "   ", null, TestData.USER_STAFF)
        }
    }

    @Test
    fun `a document that is not owned by the firm has no correction path`() {
        // No files row, no metadata row for this document id:
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.OTHER_DOC,
                "companyName", "X", null, TestData.USER_STAFF)
        }
        assertTrue(ex.message!!.contains("not found or not owned"))
    }

    // ── 7. capability gate (D-010) ────────────────────────────────────────

    @Test
    fun `a read-only user is refused and the denial is sealed to the audit chain`() {
        seedDocument(TestData.DOC, """{}""")

        val ex = org.junit.jupiter.api.Assertions.assertThrows(
            com.nexora.capture.review.UnauthorizedReviewerException::class.java
        ) {
            service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
                "companyName", "X", null, TestData.USER_READONLY)
        }
        assertTrue(
            ex.message!!.contains(TestData.USER_READONLY),
            "the acting user is named on the refusal"
        )

        // The denial is sealed (the queue's denial action, op=correct):
        val denied = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = 'document_review.denied'"
        )["n"] as Number).toInt()
        assertEquals(1, denied)
        // ...and nothing was corrected:
        val corrections = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_corrections"
        )["n"] as Number).toInt()
        assertEquals(0, corrections, "a refused correction writes no correction row")
    }

    @Test
    fun `an inactive user is refused even though their role carries a write capability`() {
        seedDocument(TestData.DOC, """{}""")
        // A distinct role id — setUp already seeded ROLE_STAFF (ACTIVE holder):
        seedUserRole(
            TestData.USER_INACTIVE, "94232222-2222-2222-2222-222222222222",
            """["client_file:write"]""", status = "INACTIVE"
        )

        org.junit.jupiter.api.Assertions.assertThrows(
            com.nexora.capture.review.UnauthorizedReviewerException::class.java
        ) {
            service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
                "companyName", "X", null, TestData.USER_INACTIVE)
        }
    }

    // ── 8. audit + tenant boundary ───────────────────────────────────────

    @Test
    fun `a correction seals a metadata_corrected audit event`() {
        seedDocument(TestData.DOC, """{}""")
        service.correctMetadata(TestData.TENANT, TestData.FIRM, TestData.DOC,
            "companyName", "ABC", null, TestData.USER_STAFF)

        val n = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.audit_events WHERE action = 'document_review.metadata_corrected'"
        )["n"] as Number).toInt()
        assertEquals(1, n)
    }

    @Test
    fun `a cross-tenant write is refused at the store boundary`() {
        seedDocument(TestData.DOC, """{}""")
        TenantContext.set(TestData.TENANT, TestData.FIRM)
        val ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            store.append(
                documentId = TestData.DOC,
                tenantId = TestData.OTHER_TENANT, firmId = TestData.FIRM,
                field = "companyName", originalValue = null, correctedValue = "X",
                correctedBy = TestData.USER_STAFF, reason = null, version = 1
            )
        }
        assertTrue(ex.message!!.contains("refusing to mix tenants"))
        TenantContext.clear()
    }
}
