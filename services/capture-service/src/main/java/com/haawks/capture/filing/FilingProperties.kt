package com.haawks.capture.filing

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Automatic-filing tunables (`haawks.capture.filing.*`).
 *
 * The spec's rule: "Create missing folders ONLY according to the approved
 * template — do not improvise a folder structure." The template is
 * therefore EXPLICIT and configurable here, in one place (§"do not invent a
 * threshold; document the chosen defaults"):
 *
 *  - [financialYearFolderFormat] — the per-year folder name. Default
 *    `FY {0}` with `{0}` replaced by the resolved financial year (e.g.
 *    `FY 2024/25`). A manual folder with the SAME name is REUSED, never
 *    duplicated.
 *  - [categoryFolders] — the 9 PRD category subfolder names (the
 *    classification category is the folder KEY, its value the name).
 *    Defaults mirror the `ClassificationCategory` names in human form.
 */
@ConfigurationProperties(prefix = "haawks.capture.filing")
data class FilingProperties(
    /**
     * Places only AUTO_PROCESS documents that pass all independent confidence
     * and evidence gates. ON by default; set CAPTURE_FILING_AUTO_FILE_ENABLED
     * to false to pause the automatic lane. Corrected documents retain
     * STAFF_ASSISTED provenance because their metadata was human-adjusted.
     */
    val autoFileEnabled: Boolean = true,
    val financialYearFolderFormat: String = "FY {0}",
    val categoryFolders: Map<String, String> = FilingProperties.DEFAULT_CATEGORY_FOLDERS
) {
    /** Render the per-year folder name (the format string with the year). */
    fun financialYearFolder(financialYear: String): String =
        financialYearFolderFormat.replace("{0}", financialYear)

    companion object {
        /** The documented defaults: one subfolder name per PRD category key. */
        val DEFAULT_CATEGORY_FOLDERS: Map<String, String> = mapOf(
            "IDENTITY_AML" to "Identity & AML",
            "ENGAGEMENT_LETTERS" to "Engagement Letters",
            "SOURCE_FINANCIAL_RECORDS" to "Source Financial Records",
            "COMPLIANCE_OUTPUTS" to "Compliance Outputs",
            "FILING_EVIDENCE" to "Filing Evidence",
            "CLIENT_APPROVALS_SIGNATURES" to "Client Approvals & Signatures",
            "WORKING_PAPERS" to "Working Papers",
            "ADVICE_CORRESPONDENCE" to "Advice & Correspondence",
            "INTERNAL_FIRM_RECORDS" to "Internal Firm Records"
        )
    }
}
