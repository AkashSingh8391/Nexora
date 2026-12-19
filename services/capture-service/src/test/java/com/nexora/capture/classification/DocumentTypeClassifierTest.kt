package com.nexora.capture.classification

import com.nexora.capture.classification.DocumentTypeClassifier.ClassificationEvidence
import com.nexora.capture.classification.DocumentTypeClassifier.ClassificationResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Classification unit tests (§8 "Test all 9 PRD categories and their
 * representative document types", plus §6 "classification must not depend
 * exclusively on filenames" and "store reasons"). No Spring context — the
 * classifier is a pure rule-based function.
 */
class DocumentTypeClassifierTest {

    private val props = com.nexora.capture.config.ClassificationProperties()

    private fun classify(text: String?, title: String? = null, filename: String? = null): ClassificationResult =
        DocumentTypeClassifier.classify(
            ClassificationEvidence(text = text, title = title, filename = filename),
            minConfidence = props.minConfidence,
            tieBand = props.tieBand
        )

    // ── one representative document type per PRD category ─────────────────

    @Test
    fun `1 IDENTITY_AML — a passport is classified and mapped`() {
        val r = classify(
            "British Passport — passport number GB5123456, identity document issued by HM Passport Office, " +
                "national identity card details on the reverse"
        )
        assertEquals(ClassificationStatus.CLASSIFIED, r.status)
        assertEquals(DocumentType.PASSPORT, r.documentType)
        assertEquals(ClassificationCategory.IDENTITY_AML, r.category)
        assertTrue(r.confidence >= props.minConfidence)
        assertTrue(r.reasons.isNotEmpty(), "a reason is stored (§6)")
    }

    @Test
    fun `1 IDENTITY_AML — a driving licence is identified`() {
        val r = classify("Driving Licence — DVLA number BEA000000, licence no 1234567")
        assertEquals(DocumentType.DRIVING_LICENCE, r.documentType)
        assertEquals(ClassificationCategory.IDENTITY_AML, r.category)
    }

    @Test
    fun `2 ENGAGEMENT_LETTERS — an engagement letter is classified`() {
        val r = classify(
            "Engagement letter and professional services agreement. " +
                "The retainer terms of engagement set out our appointment as your accountant."
        )
        assertEquals(DocumentType.ENGAGEMENT_LETTER, r.documentType)
        assertEquals(ClassificationCategory.ENGAGEMENT_LETTERS, r.category)
    }

    @Test
    fun `3 SOURCE_FINANCIAL_RECORDS — a bank statement is classified`() {
        val r = classify(
            "Bank Statement — Account Number 12345678, Opening Balance 1200.00, " +
                "Closing Balance 2400.00, full transaction list for the month"
        )
        assertEquals(DocumentType.BANK_STATEMENT, r.documentType)
        assertEquals(ClassificationCategory.SOURCE_FINANCIAL_RECORDS, r.category)
    }

    @Test
    fun `3 SOURCE_FINANCIAL_RECORDS — an invoice is classified`() {
        val r = classify("Invoice No 2026-014 — amount due 1234.50 GBP, payment terms 30 days, your invoice")
        assertEquals(DocumentType.INVOICE, r.documentType)
        assertEquals(ClassificationCategory.SOURCE_FINANCIAL_RECORDS, r.category)
    }

    @Test
    fun `invoice layout with invoice id due date and payment terms receives useful confidence`() {
        val r = classify(
            "Demo Invoice — Invoice ID CSD-DEMO-2026-119 — Invoice date 2026-12-10 — " +
                "Due date 2026-12-24 — Bill To Viyam — Payment terms 14 days"
        )
        assertEquals(ClassificationStatus.CLASSIFIED, r.status)
        assertEquals(DocumentType.INVOICE, r.documentType)
        assertEquals(ClassificationCategory.SOURCE_FINANCIAL_RECORDS, r.category)
        assertEquals(2.0 / 3.0, r.confidence, 0.001)
    }

    @Test
    fun `4 COMPLIANCE_OUTPUTS — a VAT return is classified`() {
        val r = classify("VAT Return — online VAT scheme, total VAT liability 450.00, VAT due to HMRC")
        assertEquals(DocumentType.VAT_RETURN, r.documentType)
        assertEquals(ClassificationCategory.COMPLIANCE_OUTPUTS, r.category)
    }

    @Test
    fun `4 COMPLIANCE_OUTPUTS — a tax computation is classified`() {
        val r = classify("Tax Computation for the tax year 2025-2026: total income tax, total taxable income")
        assertEquals(DocumentType.TAX_COMPUTATION, r.documentType)
        assertEquals(ClassificationCategory.COMPLIANCE_OUTPUTS, r.category)
    }

    @Test
    fun `5 FILING_EVIDENCE — a filing confirmation is classified`() {
        val r = classify("Filing Confirmation — submission received by HMRC, HMRC reference 51234567890, acknowledged")
        assertEquals(DocumentType.FILING_CONFIRMATION, r.documentType)
        assertEquals(ClassificationCategory.FILING_EVIDENCE, r.category)
    }

    @Test
    fun `6 CLIENT_APPROVALS_SIGNATURES — a signed approval is classified`() {
        val r = classify("Signed Approval: authorised signatory, signed by J. Smith, signed and dated 01/02/2026")
        assertEquals(DocumentType.SIGNED_APPROVAL, r.documentType)
        assertEquals(ClassificationCategory.CLIENT_APPROVALS_SIGNATURES, r.category)
    }

    @Test
    fun `7 WORKING_PAPERS — a reconciliation is classified`() {
        val r = classify("Bank Reconciliation — reconciled items, discrepancy of 12.00, adjustment entry recorded")
        assertEquals(DocumentType.RECONCILIATION, r.documentType)
        assertEquals(ClassificationCategory.WORKING_PAPERS, r.category)
    }

    @Test
    fun `8 ADVICE_CORRESPONDENCE — an advisory letter is classified`() {
        val r = classify("Advisory letter: we advise you to consider this recommendation; our advice to you is as follows")
        assertEquals(DocumentType.ADVISORY_LETTER, r.documentType)
        assertEquals(ClassificationCategory.ADVICE_CORRESPONDENCE, r.category)
    }

    @Test
    fun `9 INTERNAL_FIRM_RECORDS — a firm policy is classified`() {
        val r = classify("Firm Policy — internal procedure for staff, compliance policy, quality control policy")
        assertEquals(DocumentType.FIRM_POLICY, r.documentType)
        assertEquals(ClassificationCategory.INTERNAL_FIRM_RECORDS, r.category)
    }

    // ── §6 rules ────────────────────────────────────────────────────────────

    @Test
    fun `classification does NOT depend exclusively on the filename`() {
        // A file NAMED like a bank statement but with no textual evidence:
        val r = classify(text = null, filename = "bank-statement.pdf")
        assertEquals(ClassificationStatus.UNCLASSIFIED, r.status)
        assertNull(r.documentType)
        assertTrue(r.reasons.first().contains("NO_TEXT_EVIDENCE"))
        // And with blank text the same holds even when the filename is present:
        val r2 = classify(text = "   ", filename = "bank-statement.pdf")
        assertEquals(ClassificationStatus.UNCLASSIFIED, r2.status)
    }

    @Test
    fun `a type below the minimum confidence is not classified`() {
        // "Invoice" alone is 1 of INVOICE's 3 independent signals → 1/3 < 0.5.
        val r = classify(text = "please find the invoice enclosed")
        assertEquals(ClassificationStatus.UNCLASSIFIED, r.status)
        assertTrue(r.reasons.first().contains("LOW_CONFIDENCE"))
        // The near-miss score is still recorded (0.33, not 0).
        assertTrue(r.confidence > 0.0 && r.confidence < props.minConfidence)
    }

    @Test
    fun `a tie between two types is not classified (no arbitrary pick)`() {
        // Two distinct types each matching ALL of their signals (VAT_RETURN 5/5
        // vs TRIAL_BALANCE 4/4 — identical top score) → not a clear win:
        val r = classify(
            text = "vat return, online vat, vat scheme, vat liability, vat due / " +
                "trial balance, general ledger, debit, credit balance"
        )
        assertEquals(ClassificationStatus.UNCLASSIFIED, r.status)
        assertTrue(r.reasons.first().contains("TYPE_TIE"))
    }

    @Test
    fun `unrelated free text is UNCLASSIFIED with reasons`() {
        val r = classify("Today was a nice day and the team had lunch at the usual place.")
        assertEquals(ClassificationStatus.UNCLASSIFIED, r.status)
        assertNull(r.category)
        assertTrue(r.reasons.isNotEmpty())
    }

    @Test
    fun `the winning type's signals are recorded in the reason`() {
        val r = classify("Bank Statement — account statement, opening balance, closing balance")
        assertEquals(ClassificationStatus.CLASSIFIED, r.status)
        assertTrue(r.reasons.first().contains("TYPE_RULE_MATCHED"))
        assertNotNull(r.reasons.first())
    }

    @Test
    fun `classification is deterministic — same evidence, same result`() {
        val a = classify("VAT Return — online VAT scheme, VAT due")
        val b = classify("VAT Return — online VAT scheme, VAT due")
        assertEquals(a, b)
    }

    @Test
    fun `every known type maps onto one of the 9 fixed PRD categories`() {
        val categories = ClassificationCategory.entries.toSet()
        assertEquals(9, categories.size, "exactly the 9 PRD categories, no more")
        DocumentType.entries.forEach { type ->
            assertTrue(categories.contains(type.category), "every type maps to a real PRD category: ${type.name}")
        }
        // Each of the 9 categories is reachable by at least one known type.
        assertEquals(categories, DocumentType.entries.map { it.category }.toSet())
    }
}
