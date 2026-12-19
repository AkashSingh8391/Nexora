package com.nexora.capture.classification

/**
 * The specific document types the pipeline can identify (§2 "Identify
 * specific document types"). A type is identified from the evidence FIRST;
 * its [category] is the *taxonomy mapping* to one of the 9 fixed PRD
 * [ClassificationCategory] values. Keeping type-identification (the
 * [DocumentTypeClassifier] rules) separate from this mapping satisfies
 * "Keep document-type identification separate from taxonomy category
 * mapping".
 *
 * [signals] are the keyword/phrase patterns that identify the type (case-
 * insensitive, run against the evidence text/title/filename). Each signal
 * contributes equally to that type's confidence, so a type is only
 * classified with confidence when enough of its defining signals are
 * actually present in the document (§5 "do not invent a confidence
 * threshold" — see [com.nexora.capture.config.ClassificationProperties]
 * for the documented, configurable thresholds).
 */
enum class DocumentType(
    val category: ClassificationCategory,
    val signals: List<String>
) {
    // ── IDENTITY_AML ──────────────────────────────────────────────────────
    PASSPORT(
        ClassificationCategory.IDENTITY_AML,
        listOf("passport", "passport number", "national identity", "id document", "identity document")
    ),
    DRIVING_LICENCE(
        ClassificationCategory.IDENTITY_AML,
        listOf("driving licence", "driving license", "dvla", "licence number", "licence no")
    ),
    IDENTITY_CARD(
        ClassificationCategory.IDENTITY_AML,
        listOf("identity card", "id card", "identity card number", "id number")
    ),
    SELF_CERTIFICATION(
        ClassificationCategory.IDENTITY_AML,
        listOf("self-certification", "self certification", "customer due diligence", "anti-money-laundering", "anti money laundering", "know your client", "aml")
    ),

    // ── ENGAGEMENT_LETTERS ───────────────────────────────────────────────
    ENGAGEMENT_LETTER(
        ClassificationCategory.ENGAGEMENT_LETTERS,
        listOf("engagement letter", "terms of engagement", "retainer", "professional services agreement", "this engagement", "appointment as our accountant")
    ),

    // ── SOURCE_FINANCIAL_RECORDS ────────────────────────────────────────
    BANK_STATEMENT(
        ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
        listOf("bank statement", "account statement", "closing balance", "opening balance", "transaction list", "account number")
    ),
    INVOICE(
        ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
        // Keep signals independent. "your invoice" / "invoice number" were
        // redundant with the generic "invoice" token and diluted confidence
        // for common invoice layouts (invoice ID + payment terms).
        listOf("invoice", "amount due", "payment terms")
    ),
    PAYROLL(
        ClassificationCategory.SOURCE_FINANCIAL_RECORDS,
        listOf("payroll", "payslip", "gross pay", "net pay", "pension contribution")
    ),

    // ── COMPLIANCE_OUTPUTS ───────────────────────────────────────────────
    VAT_RETURN(
        ClassificationCategory.COMPLIANCE_OUTPUTS,
        listOf("vat return", "online vat", "vat scheme", "vat liability", "vat due")
    ),
    TAX_COMPUTATION(
        ClassificationCategory.COMPLIANCE_OUTPUTS,
        listOf("tax computation", "self assessment", "total income tax", "tax year", "total taxable income")
    ),

    // ── FILING_EVIDENCE ──────────────────────────────────────────────────
    FILING_CONFIRMATION(
        ClassificationCategory.FILING_EVIDENCE,
        listOf("filing confirmation", "submission received", "hmrc reference", "acknowledged", "receipt of filing", "confirmed as received")
    ),

    // ── CLIENT_APPROVALS_SIGNATURES ─────────────────────────────────────
    SIGNED_APPROVAL(
        ClassificationCategory.CLIENT_APPROVALS_SIGNATURES,
        listOf("signed approval", "authorised signatory", "signed by", "client signature", "authorisation", "signed and dated")
    ),

    // ── WORKING_PAPERS ──────────────────────────────────────────────────
    RECONCILIATION(
        ClassificationCategory.WORKING_PAPERS,
        listOf("reconciliation", "reconciled", "bank reconciliation", "discrepancy", "adjustment entry")
    ),
    TRIAL_BALANCE(
        ClassificationCategory.WORKING_PAPERS,
        listOf("trial balance", "general ledger", "debit", "credit balance")
    ),

    // ── ADVICE_CORRESPONDENCE ───────────────────────────────────────────
    ADVISORY_LETTER(
        ClassificationCategory.ADVICE_CORRESPONDENCE,
        listOf("advisory letter", "we advise", "this letter is intended", "recommendation", "our advice", "advice to")
    ),
    EMAIL_CORRESPONDENCE(
        ClassificationCategory.ADVICE_CORRESPONDENCE,
        listOf("dear ", "best regards", "kind regards", "re:", "reply by")
    ),

    // ── INTERNAL_FIRM_RECORDS ───────────────────────────────────────────
    FIRM_POLICY(
        ClassificationCategory.INTERNAL_FIRM_RECORDS,
        listOf("firm policy", "internal procedure", "staff manual", "compliance policy", "quality control policy", "internal firm")
    );

    /** Canonical human-readable folder name for each supported classifier type. */
    val folderName: String
        get() = when (this) {
            BANK_STATEMENT -> "Bank Statements"
            INVOICE -> "Invoices"
            else -> name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }
        }

    companion object {
        fun fromName(name: String?): DocumentType? = name?.let { runCatching { valueOf(it) }.getOrNull() }
    }
}
