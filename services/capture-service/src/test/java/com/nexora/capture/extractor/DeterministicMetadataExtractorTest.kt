package com.nexora.capture.extractor

import com.nexora.capture.domain.DocumentMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Unit tests for [DeterministicMetadataExtractor] — the §2 field requirements
 * and the §5 validation rules, exercised WITHOUT a Spring context (pure
 * function): basic extraction, edge cases, and the "never invent / never
 * confuse" guarantees.
 */
class DeterministicMetadataExtractorTest {

    private val extractor = DeterministicMetadataExtractor

    private fun metadataOf(text: String): DocumentMetadata =
        extractor.extract(text).metadata

    // ── A. Client / business fields (§2) ───────────────────────────────────

    @Test
    fun `extracts company name from a labelled line`() {
        val m = metadataOf("""
            Invoice
            Company Name: ABC Limited
            Billing Date: 2026-11-15
        """.trimIndent())
        assertEquals("ABC Limited", m.companyName)
        assertNull(m.clientName)
    }

    @Test
    fun `extracts client name and trading name`() {
        val m = metadataOf(
            "Client Name: John Smith\n" +
                "Business Name: Smith & Co LLP\n" +
                "Trading As: Smith Accounting"
        )
        assertEquals("John Smith", m.clientName)
        assertEquals("Smith & Co LLP", m.companyName)
        assertEquals("Smith Accounting", m.tradingName)
    }

    @Test
    fun `client fields stop before adjacent OCR table columns`() {
        val m = metadataOf(
            "Client reference VYM-TEST-6402 Due date 2026-12-24\n" +
                "Client name Viyam Client ID VYM-TEST-6402"
        )
        assertEquals("Viyam", m.clientName)
        assertEquals("VYM-TEST-6402", m.clientReferenceNumber)
    }

    @Test
    fun `a customer-name label names the billed client, on a cross-line table`() {
        // The Ram_Bill root cause: OCR emits "Customer name" / "Ram" on
        // separate lines, and "Client ID" / "RAM0001" below it. The recipient
        // ("Customer" on a bill) IS the client we file for.
        val m = metadataOf(
            "Customer name\n" +
                "Ram\n" +
                "Client ID\n" +
                "RAM0001"
        )
        assertEquals("Ram", m.clientName)
        assertEquals("RAM0001", m.clientReferenceNumber)
    }

    @Test
    fun `the document heading or vendor is never taken as the client`() {
        // A utility/issuer bill: the heading + "Issued By" name the vendor,
        // "Customer name" names the recipient. Only the recipient is the
        // client — the issuer must not leak into clientName/companyName.
        val m = metadataOf(
            "EVERGREEN UTILITIES DEMO\n" +
                "INVENTED SERVICE PROVIDER\n" +
                "Customer name\n" +
                "Ram\n" +
                "Issued By\n" +
                "Evergreen Utilities"
        )
        assertEquals("Ram", m.clientName)
        // The vendor line "EVERGREEN UTILITIES DEMO" is a heading, not a
        // "Company Name:" label — it must not be captured as the company.
        assertNull(m.companyName)
        // "Issued By" records the issuing organisation, not the client.
        assertEquals("Evergreen Utilities", m.issuingOrganisation)
    }

    @Test
    fun `a bank-statement account-holder label names the client, on a cross-line table`() {
        // The Vikram statement root cause: OCR emits "Account Holder" /
        // "Vikram" on separate lines under the issuing bank's heading. The
        // holder of the account is the client the statement is about; the
        // bank's name (heading) must never be read as the client.
        val m = metadataOf(
            "MOONSTONE COMMUNITY BANK\n" +
                "SAMPLE ACCOUNT STATEMENT\n" +
                "Account Holder\n" +
                "Vikram\n" +
                "Client ID\n" +
                "VK00045\n" +
                "Account Type\n" +
                "Demo Savings\n" +
                "Sample Account ID\n" +
                "MCB-DEMO-008452"
        )
        assertEquals("Vikram", m.clientName)
        assertEquals("VK00045", m.clientReferenceNumber)
        // The issuer heading is a document heading, not a "Company Name:"
        // label — it must not be captured as the company or client.
        assertNull(m.companyName)
        assertFalse(m.clientName.equals("Moonstone Community Bank", ignoreCase = true),
            "the issuing bank's heading must never be read as the client")
        // "Account Type" / "Sample Account ID" are distinct labels and must
        // not be confused with the account holder (they are not the client).
        assertFalse(m.clientName.equals("Demo Savings", ignoreCase = true))
        assertFalse(m.clientName.equals("MCB-DEMO-008452", ignoreCase = true))
    }

    @Test
    fun `a bill-to block still yields the recipient as the client`() {
        val m = metadataOf(
            "Bill To:\n" +
                "Viyam\n" +
                "Email viyam@example.com\n" +
                "Phone 9754676318"
        )
        assertEquals("Viyam", m.clientName)
    }

    @Test
    fun `registration numbers keep leading zeros and are not treated as money`() {
        val m = metadataOf("Company Reg No: 000456789\nVAT Registration No: GB123456789")
        assertEquals("000456789", m.companyRegistrationNumber, "leading zeros preserved")
        assertEquals("GB123456789", m.vatNumber)
        // The 9-digit registration run is never mis-read as an amount.
        assertNull(m.totalAmount)
    }

    @Test
    fun `vat number is captured when the GB format is present anywhere`() {
        val m = metadataOf("Registered in England no. 51234567\nGB990123456")
        assertEquals("51234567", m.companyRegistrationNumber)
        assertEquals("GB990123456", m.vatNumber)
    }

    @Test
    fun `tax reference and client reference are extracted`() {
        val m = metadataOf("Tax Reference: XY123456Z\nOur Reference: ACC-2026/014")
        assertEquals("XY123456Z", m.taxReference)
        assertEquals("ACC-2026/014", m.clientReferenceNumber)
    }

    // ── B. Document information (§2) ──────────────────────────────────────

    @Test
    fun `document date is normalised to ISO when parseable`() {
        val m = metadataOf("Date: 2026-11-15\nIssue Date: 2026-11-15")
        assertEquals("2026-11-15", m.documentDate)
        assertEquals("2026-11-15", m.issueDate)
    }

    @Test
    fun `an invalid calendar date is rejected, not repaired (2026-02-31)`() {
        val m = metadataOf("Date: 2026-02-31")
        assertNull(m.documentDate, "31 Feb is not a valid date and must not be silently fixed")
    }

    @Test
    fun `document type and category stay null by design (classification owns them)`() {
        val m = metadataOf("This is a VAT return for the year 2026")
        assertNull(m.documentType)
        assertNull(m.documentCategory)
    }

    @Test
    fun `issuing organisation and language are extracted when labelled`() {
        val m = metadataOf("Issued By: HM Revenue & Customs\nLanguage: en-GB")
        assertEquals("HM Revenue & Customs", m.issuingOrganisation)
        assertEquals("EN-GB", m.documentLanguage)
    }

    // ── C. Financial information (§2) ─────────────────────────────────────

    @Test
    fun `amounts are captured label-anchored and normalised to digits`() {
        val m = metadataOf(
            "Total Amount: £1,234.50\n" +
                "Net Amount: 500.00\n" +
                "VAT Amount: £234.50\n" +
                "Currency: GBP"
        )
        assertEquals("1234.50", m.totalAmount)
        assertEquals("500.00", m.netAmount)
        assertEquals("234.50", m.taxAmount)
        assertEquals("GBP", m.currency)
        // The original normalised-from value is preserved in raw.
        assertNotNull(m.raw["totalAmount"])
    }

    @Test
    fun `a bare digit run with no label or currency is NOT treated as money`() {
        val m = metadataOf("Account Number 123456789012345\nRef 0001")
        assertNull(m.totalAmount)
        assertNull(m.netAmount)
        assertNull(m.taxAmount)
    }

    @Test
    fun `financial year and tax year are normalised to start-end form`() {
        val m = metadataOf("Financial Year: 2025-26\nTax Year: 2025-2026")
        assertEquals("2025-2026", m.financialYear)
        assertEquals("2025-2026", m.taxYear)
    }

    @Test
    fun `accounting period is built from labelled start and end dates`() {
        val m = metadataOf(
            "Financial Period Start Date: 2025-04-01\n" +
                "Financial Period End Date: 2026-03-31\n" +
                "Tax Period: 2025-2026"
        )
        assertEquals("2025-04-01", m.periodStartDate)
        assertEquals("2026-03-31", m.periodEndDate)
        assertEquals("2025-04-01 to 2026-03-31", m.accountingPeriod)
        assertEquals("2025-2026", m.taxPeriod)
    }

    @Test
    fun `due date and deadline are extracted`() {
        val m = metadataOf("Due Date: 2027-01-05")
        assertEquals("2027-01-05", m.dueDate)
        assertEquals("2027-01-05", m.deadline, "deadline defaults to dueDate when present")
    }

    // ── E. Address / contact (§2) ─────────────────────────────────────────

    @Test
    fun `registered and business addresses are captured as blocks`() {
        val m = metadataOf(
            "Registered Address: 1 High Street\n" +
                "London\n" +
                "W1 1AA\n" +
                "Business Address: 200 Oxford Street\n" +
                "London\n" +
                "W1J 1AA"
        )
        assertTrue(m.registeredAddress!!.contains("1 High Street"))
        assertTrue(m.businessAddress!!.contains("200 Oxford Street"))
    }

    @Test
    fun `email phones and postcodes are collected`() {
        val m = metadataOf(
            "Contact: accounts@abc.co.uk\n" +
                "Phone: +44 20 7946 0958\n" +
                "Address: 1 High Street, London W1A 1AA"
        )
        assertEquals(listOf("accounts@abc.co.uk"), m.emails)
        assertEquals(1, m.phones.size)
        assertTrue(m.postcodes.any { it.contains("W1A") || it.contains("W1A 1AA") })
    }

    // ── §5 validation rules ────────────────────────────────────────────────

    @Test
    fun `missing values stay null, never invented`() {
        val m = metadataOf("Just some free text with no structured labels at all.")
        assertNull(m.companyName)
        assertNull(m.totalAmount)
        assertNull(m.documentDate)
        assertTrue(m.flags.isEmpty())
    }

    @Test
    fun `blank text yields an empty result with zero fields extracted`() {
        val result = extractor.extract("   ")
        assertEquals(0, result.fieldsExtracted)
        assertNull(result.metadata.companyName)
    }

    @Test
    fun `conflicting company names are not silently picked, they are flagged`() {
        val m = metadataOf(
            "Company Name: ABC Limited\n" +
                "Company Name: DEF plc"
        )
        assertNull(m.companyName, "no arbitrary selection among conflicting candidates")
        assertTrue(m.flags.contains("MULTIPLE_COMPANY_NAMES"))
        // The original candidates are retained for downstream review.
        assertTrue(m.raw.containsKey("MULTIPLE_COMPANY_NAMES"))
    }

    @Test
    fun `multiple conflicting dates are flagged and left null`() {
        val m = metadataOf("Date: 2026-01-01\nDate: 2026-06-01")
        assertNull(m.documentDate)
        assertTrue(m.flags.contains("MULTIPLE_DATES"))
    }

    @Test
    fun `ambiguous amounts are flagged rather than guessed`() {
        val m = metadataOf("Total Amount: £100.00\nTotal Amount: £200.00")
        assertNull(m.totalAmount)
        assertTrue(m.flags.contains("AMBIGUOUS_AMOUNT"))
    }

    @Test
    fun `text above the cap is truncated and flagged`() {
        val big = "Company Name: Big Corp".repeat(40) // 520 chars
        val result = extractor.extract(big, null, maxTextChars = 50)
        assertTrue(result.metadata.flags.contains("TEXT_TRUNCATED"))
    }

    @Test
    fun `the same input text always yields the same result (deterministic, memoisable)`() {
        val text = "Company Name: ABC Ltd\nTotal Amount: £5.00\nDate: 2026-04-01"
        val a = extractor.extract(text)
        val b = extractor.extract(text)
        assertEquals(a.metadata, b.metadata)
        assertEquals(a.cacheKey, b.cacheKey)
        assertEquals(a.fieldsExtracted, b.fieldsExtracted)
    }

    @Test
    fun `the cache key is the sha of the normalised text`() {
        val r = extractor.extract("Company Name: X")
        assertNotNull(r.cacheKey)
        assertEquals(64, r.cacheKey.length)
        assertFalse(r.cacheKey.isBlank())
    }
}
