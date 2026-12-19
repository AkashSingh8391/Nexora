package com.nexora.capture.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The structured metadata result, persisted as JSONB in
 * `tenant_common.document_metadata.metadata`.
 *
 * Contract (proposed in `docs/OCR-INTEGRATION-CONTRACT.md`):
 *  - Every field is nullable; `null` means "not found in the document
 *    text". The extractor NEVER invents values (§5).
 *  - Amounts are strings, preserving the exact extracted digits
 *    (normalisation strips `£`/`,`/currency labels; the original form is
 *    kept in [raw]).
 *  - Company registration numbers keep leading zeros (stored as string,
 *    never parsed to a number).
 *  - Date fields are ISO `yyyy-MM-dd` strings when a parseable date was
 *    found; conflicting/ambiguous candidates are left null and flagged in
 *    [flags] — no arbitrary selection.
 *  - [documentType] / [documentCategory] stay null by design: deciding what
 *    the document *is* is the classification stage's job (§7/§11).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class DocumentMetadata(
    @JsonProperty("clientName") val clientName: String? = null,
    @JsonProperty("companyName") val companyName: String? = null,
    @JsonProperty("tradingName") val tradingName: String? = null,
    @JsonProperty("companyRegistrationNumber") val companyRegistrationNumber: String? = null,
    @JsonProperty("vatNumber") val vatNumber: String? = null,
    @JsonProperty("taxReference") val taxReference: String? = null,
    @JsonProperty("clientReferenceNumber") val clientReferenceNumber: String? = null,

    @JsonProperty("documentTitle") val documentTitle: String? = null,
    @JsonProperty("documentType") val documentType: String? = null,
    @JsonProperty("documentDate") val documentDate: String? = null,
    @JsonProperty("documentCategory") val documentCategory: String? = null,
    @JsonProperty("issuingOrganisation") val issuingOrganisation: String? = null,
    @JsonProperty("documentLanguage") val documentLanguage: String? = null,

    @JsonProperty("totalAmount") val totalAmount: String? = null,
    @JsonProperty("netAmount") val netAmount: String? = null,
    @JsonProperty("taxAmount") val taxAmount: String? = null,
    @JsonProperty("currency") val currency: String? = null,
    @JsonProperty("financialYear") val financialYear: String? = null,
    @JsonProperty("taxYear") val taxYear: String? = null,
    @JsonProperty("accountingPeriod") val accountingPeriod: String? = null,

    @JsonProperty("issueDate") val issueDate: String? = null,
    @JsonProperty("dueDate") val dueDate: String? = null,
    @JsonProperty("taxPeriod") val taxPeriod: String? = null,
    @JsonProperty("periodStartDate") val periodStartDate: String? = null,
    @JsonProperty("periodEndDate") val periodEndDate: String? = null,
    @JsonProperty("deadline") val deadline: String? = null,

    @JsonProperty("registeredAddress") val registeredAddress: String? = null,
    @JsonProperty("businessAddress") val businessAddress: String? = null,
    @JsonProperty("emails") val emails: List<String> = emptyList(),
    @JsonProperty("phones") val phones: List<String> = emptyList(),
    @JsonProperty("postcodes") val postcodes: List<String> = emptyList(),

    /** Ambiguity / quality flags (MULTIPLE_DATES, AMBIGUOUS_AMOUNT, TEXT_TRUNCATED, …). */
    @JsonProperty("flags") val flags: List<String> = emptyList(),
    /** Original extracted values where normalisation was applied. */
    @JsonProperty("raw") val raw: Map<String, String> = emptyMap()
)

/**
 * Provenance of the OCR/text the extraction ran on — stored alongside the
 * result so the later confidence-evaluation stage can judge the input.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ExtractionProvenance(
    @JsonProperty("provider") val provider: String? = null,
    @JsonProperty("model") val model: String? = null,
    @JsonProperty("pages") val pages: Int? = null,
    @JsonProperty("confidence") val confidence: Double? = null,
    @JsonProperty("source") val source: String? = null,
    @JsonProperty("mimeType") val mimeType: String? = null,
    @JsonProperty("textSha256") val textSha256: String? = null
)
