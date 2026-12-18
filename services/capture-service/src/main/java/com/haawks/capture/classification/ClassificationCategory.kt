package com.haawks.capture.classification

/**
 * The 9 fixed PRD document categories (§2 of the classification/matching
 * task). A document's *specific type* is identified first, then mapped to
 * exactly one of these categories (or none, when the type is unknown).
 *
 * These are processing statuses for the pipeline — they are NOT the V28
 * document-lifecycle statuses on `files` (§9: those are never touched).
 */
enum class ClassificationCategory {
    IDENTITY_AML,
    ENGAGEMENT_LETTERS,
    SOURCE_FINANCIAL_RECORDS,
    COMPLIANCE_OUTPUTS,
    FILING_EVIDENCE,
    CLIENT_APPROVALS_SIGNATURES,
    WORKING_PAPERS,
    ADVICE_CORRESPONDENCE,
    INTERNAL_FIRM_RECORDS
}
