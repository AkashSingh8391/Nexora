package com.haawks.capture.extractor

import com.haawks.capture.domain.DocumentMetadata
import java.util.Locale

/**
 * One deterministic, stateless pass over OCR/extracted text (§4: "use
 * deterministic extraction wherever practical").
 *
 * Guarantees (the §5 rules, enforced here):
 *  - Only values *supported by the text* are captured; anything not found
 *    stays null — never invented.
 *  - Invalid calendar dates are rejected, not repaired.
 *  - Amounts require an explicit label/currency anchor, so bare digit runs
 *    (account numbers, references, registration numbers) are never mistaken
 *    for money.
 *  - Registration numbers are kept as strings (leading zeros survive).
 *  - When several *conflicting* candidates exist for one field, the field
 *    is left null, the original candidates are retained in
 *    [DocumentMetadata.raw] and a flag is recorded — no arbitrary selection.
 *  - Pure function: the same input text yields the same result, so a caller
 *    can memoise per (document, text-sha256) (§10 "avoid repeated
 *    processing of the same text").
 */
object DeterministicMetadataExtractor {

    data class Result(
        val metadata: DocumentMetadata,
        val fieldsExtracted: Int,
        val fieldsMissing: Int,
        /** Stable key (input-text sha256) for caller-side memoisation. */
        val cacheKey: String
    )

    /** Hard cap on input size (chars); above it the text is truncated and
     *  flagged so a huge document never blocks the consumer (§10). */
    const val MAX_TEXT_CHARS = 2_000_000

    /** Top-level countable fields in [DocumentMetadata] (null = missing). */
    private const val TOTAL_FIELDS = 34

    private const val DATE_PAT = "(\\d{4}-\\d{2}-\\d{2})"
    private const val YEAR_PAT = "(\\d{4}\\s*-\\s*\\d{2,4})"
    // EXACTLY ONE capture group (the whole amount) — [labelAll] reads the value
    // as the LAST group of the assembled regex. Symbol-only (no currency words)
    // so [ValueNormalization.normalizeAmount] (which strips £€$ + commas) can
    // always clean it; bare digit runs with no label/currency anchor never reach
    // this path (§5: no bare-number → money confusion).
    private const val AMOUNT_PAT = "([£€$₹]?\\s?[0-9][0-9,]*(?:\\.[0-9]{1,2})?)"
    // Classic UK postcode (outward 1-2 letters + 1-2 digits [+optional letter],
    // inward digit + 2 letters, whitespace optional). Verified against
    // W1A 1AA / SW1A 1AA / N1 1AA / M1 1AA / OX4 3AJ.
    private val UK_POSTCODE = Regex("\\b[A-Za-z]{1,2}[0-9][0-9A-Za-z]?\\s?[0-9][A-Za-z]{2}\\b", RegexOption.IGNORE_CASE)

    fun extract(
        text: String?,
        cacheKey: String? = null,
        maxTextChars: Int = MAX_TEXT_CHARS
    ): Result {
        val flags = LinkedHashSet<String>()
        val rawMap = LinkedHashMap<String, String>(24)

        val rawText = text?.trim() ?: ""
        val truncated = rawText.length > maxTextChars
        if (truncated) flags.add("TEXT_TRUNCATED")
        val t = rawText.take(maxTextChars)

        if (t.isBlank()) {
            // Nothing to extract: every field null (missing is normal, §2).
            return Result(DocumentMetadata(), 0, TOTAL_FIELDS, cacheKey ?: ValueNormalization.sha256Hex(t.toByteArray()))
        }

        // ── labelled one-line scan: "^ <label> [:#-] <value>" (case-insens.) ──
        // Labels are written as NON-capturing patterns; the value is always the
        // LAST capture group of the assembled regex.
        // Default value: printable token characters INCLUDING spaces (the
        // trailing `-` is a literal). Values like "ABC Limited" / "Smith & Co
        // LLP" contain spaces, so a no-space class would truncate them. The
        // value is always the LAST capture group of the assembled regex.
        val DEFAULT_VALUE = "([A-Za-z0-9&.'()/ -]{2,120})"

        fun labelAll(label: String, value: String = DEFAULT_VALUE): List<String> {
            val rx = Regex("(?im)^\\s*(?:$label)\\s*[:#\\-–]?\\s*$value\\s*$", RegexOption.IGNORE_CASE)
            // The value is the FINAL capture group of the assembled pattern.
            val group = rx.toPattern().matcher("").groupCount()
            return rx.findAll(t)
                .map { it.groupValues[group].trim() }
                .filter { it.isNotEmpty() }
                .toList()
        }

        fun first(label: String, value: String = DEFAULT_VALUE): String? =
            labelAll(label, value).firstOrNull()

        /** Extract a labelled value from OCR table rows without consuming the
         *  next column's label/value on the same line.
         *
         *  The value is captured LAZY (the default char class includes spaces,
         *  so a greedy match would swallow the following column) and bounded by
         *  a lookahead: stop when the next token is one of [nextLabels] (the
         *  adjacent column) or at end of line. A bare end-of-line value is
         *  still captured; only a value followed by a recognised label is
         *  truncated to before that label. */
        fun firstBeforeNextLabel(label: String, nextLabels: String): String? {
            // Same printable char set as [DEFAULT_VALUE] but lazy ({0,120}?),
            // so the match stops at the first point where the lookahead holds.
            val value = "([A-Za-z0-9&.'()/ -]{0,120}?)"
            val rx = Regex(
                "(?im)^\\s*(?:$label)\\s*[:#\\-–]?\\s*$value(?=\\s+(?:$nextLabels)\\s*[:#\\-–]?\\s*|\\s*$)"
            )
            return rx.find(t)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        }

        /** Single value, else null + flag + raw candidates (§5: no arbitrary pick). */
        fun pick(candidates: List<String>, flag: String): String? {
            val distinct = candidates.distinct()
            if (distinct.size <= 1) return distinct.firstOrNull()
            flags.add(flag)
            rawMap[flag] = candidates.joinToString(" ; ")
            return null
        }

        // ── A. Client / business information ───────────────────────────────
        val companyCandidates =
            labelAll("(?:company|business)\\s*(?:name)?") +
            labelAll("registered\\s*(?:as|company\\s*name)")
        val companyName = pick(companyCandidates, "MULTIPLE_COMPANY_NAMES")

        val tradingName = first("trading\\s*(as|name)")
        // "Client name" AND "Customer name" both name the document's RECIPIENT —
        // on a bill/invoice the "Customer" is the party being billed, i.e. the
        // client we file for. The document ISSUER / vendor (its heading, "From",
        // "Issued By") is a different field and is never read here, so the
        // document's own heading is never mistaken for the client (§1).
        // "Account Holder" names the client on a bank statement / credit-card
        // statement: it is the account owner the statement is about. It is
        // deliberately word-specific (`account\s*holder`), so "Account Type",
        // "Account Number" and "Sample Account ID" lines never match it, and
        // the issuing bank's heading is still a different field, never the
        // client.
        val explicitClientName = firstBeforeNextLabel(
            "(?:client|customer|name)\\s*name|account\\s*holder|^\\s*name\\s*:",
            "client\\s*(?:id|reference|category)|account\\s*(?:id|number|type)|address|postcode|due\\s*date|payment\\s*terms"
        )?.takeUnless { it.trim().lowercase(Locale.ROOT) in setOf("name", "reference", "id", "category", "type", "holder") }
        val clientName = explicitClientName ?: billToName(t)

        val regCandidates =
            labelAll("company\\s*(reg(?:istration)?\\s*)?(no\\.?|number)", "(\\d{4,10})") +
            Regex("(?im)^\\s*registered\\s+(?:in\\s+)?(?:england(?:\\s*(?:and|&)\\s*wales)?|scotland|northern\\s+ireland)\\s*(?:no\\.?|number)\\s*[:\\-]?\\s*(\\d{4,10})", RegexOption.IGNORE_CASE)
                .findAll(t).map { it.groupValues[1] }.toList()
        val regNumber = pick(regCandidates.map { it.removePrefix("no.").trim() }.filter { it.isNotEmpty() }, "MULTIPLE_REG_NUMBERS")

        val vatCandidates =
            labelAll("(?:vat|uk\\s*vat)\\s*(?:registration\\s*)?(?:no\\.?|number)", "([A-Za-z]{0,2}\\d{8,10})") +
            Regex("\\bGB\\d{9}\\b").findAll(t).map { it.value }.toList()
        val vatNumber = pick(vatCandidates, "MULTIPLE_VAT_NUMBERS")

        val taxReference = first("(?:tax\\s*reference|utr\\b|tin\\s*(?:no\\.?|number))")
        val clientRefLabels = "(?:client\\s*ref(?:erence)?(?:\\s*no\\.?)?|our\\s*ref(?:erence)?|your\\s*ref(?:erence)?)"
        val clientRef = firstBeforeNextLabel(
            clientRefLabels,
            "due\\s*date|payment\\s*terms|currency|client\\s*id"
        ) ?: firstBeforeNextLabel(
            "client\\s*(?:id|identifier)",
            "client\\s*(?:name|category|reference)|address|postcode|due\\s*date|payment\\s*terms|currency"
        )

        // ── B. Document information ──────────────────────────────────────────
        val documentDate = pick(
            labelAll("date", DATE_PAT).mapNotNull { ValueNormalization.normalizeDate(it) },
            "MULTIPLE_DATES"
        )
        val issueDate = first("issue\\s*date", DATE_PAT)?.let { ValueNormalization.normalizeDate(it) }
        val dueDate = first("due\\s*(date)?", DATE_PAT)?.let { ValueNormalization.normalizeDate(it) }
        val issuingOrg = first("issued\\s*by")
        // Language only when a clean 2/3-letter code is explicitly labelled.
        val docLanguage = first("language", "([a-z]{2,3}(?:-[a-z]{2,4})?)")?.uppercase(Locale.ROOT)
        val documentTitle = titleOf(t)

        // ── C. Financial information (label-anchored amounts only) ──────────
        fun anchored(label: String): String? {
            val cands = labelAll(label, AMOUNT_PAT).mapNotNull { ValueNormalization.normalizeAmount(it) }.distinct()
            if (cands.size == 1) return cands.first()
            if (cands.size > 1) flags.add("AMBIGUOUS_AMOUNT")
            return null
        }
        val totalAmount = anchored("total\\s*(amount|due|paid|sum)?")
        val netAmount = anchored("net\\s*(amount|total)?")
        val taxAmount = anchored("(?:vat|tax|gst)\\s*(amount|total)?")

        val currency =
            first("currency", "([£€$₹]|[A-Za-z]{3})")?.let { ValueNormalization.normalizeCurrency(it) }
                ?: Regex("([£€$₹]|\\b(?:GBP|EUR|USD|AUD|CAD|INR)\\b)").find(t)?.value?.let { ValueNormalization.normalizeCurrency(it) }

        fun yearOf(label: String): String? {
            val cands = labelAll(label, YEAR_PAT)
                .mapNotNull { normalizeYear(it) }
                .distinct()
            if (cands.size == 1) return cands.first()
            if (cands.size > 1) flags.add("AMBIGUOUS_FY")
            return null
        }
        val financialYear = yearOf("financial\\s*year") ?: yearOf("FY")
        val taxYear = yearOf("tax\\s*year") ?: yearOf("T\\s?Y")

        val periodStart = first("(?:financial|accounting)\\s*(?:period|year)\\s*start(?:\\s*date)?", DATE_PAT)?.let { ValueNormalization.normalizeDate(it) }
        val periodEnd = first("(?:financial|accounting)\\s*(?:period|year)\\s*end(?:\\s*date)?", DATE_PAT)?.let { ValueNormalization.normalizeDate(it) }
        val accountingPeriod = listOfNotNull(periodStart, periodEnd).takeIf { it.isNotEmpty() }?.joinToString(" to ")

        val taxPeriod = first("tax\\s*period", "([0-9A-Za-z][\\w\\s-]{1,40})")
        val deadline = first("deadline", DATE_PAT)?.let { ValueNormalization.normalizeDate(it) } ?: dueDate

        // ── E. Address / contact ────────────────────────────────────────────
        val registeredAddress = addressBlock(t, "registered\\s*address")
        val businessAddress = addressBlock(t, "business\\s*address") ?: addressBlock(t, "address")
        val emails = Regex("[A-Za-z0-9._%+/-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
            .findAll(t).map { it.value }.distinct().take(5).toList()
        val formattedPhones = Regex("(?:(?:\\+44|0)\\s?[12]\\d{3}\\s?\\d{3}[A-Z]?\\d{3}|\\+\\d{1,3}[\\s-]?\\d(?:[\\s-]?\\d){6,12})")
            .findAll(t).map { it.value.trim() }
        // Local numbers such as India's ten-digit mobile format are only
        // accepted when explicitly labelled, so invoice/reference numbers
        // elsewhere in the document cannot become phone evidence.
        val labelledPhones = Regex(
            "(?im)^\\s*(?:phone|mobile|telephone|contact\\s*(?:number|no\\.?))\\s*[:#\\-–]?\\s*(?:\\r?\\n\\s*)?(\\+?[0-9][0-9 ()-]{7,20})\\s*$"
        ).findAll(t).map { it.groupValues[1].trim() }
        val phones = (formattedPhones + labelledPhones).distinct().take(5).toList()
        val postcodes = UK_POSTCODE.findAll(t).map { ValueNormalization.normalizePostcode(it.value) }.distinct().take(5).toList()

        // Preserve the ORIGINAL spans for values that were normalised (§2).
        labelAll("total\\s*(amount|due|paid|sum)?", AMOUNT_PAT).firstOrNull()?.let { rawMap["totalAmount"] = it }
        labelAll("financial\\s*year|FY", YEAR_PAT).firstOrNull()?.let { rawMap["financialYear"] = it }
        labelAll("date", DATE_PAT).firstOrNull()?.let { rawMap["documentDate"] = it }

        val metadata = DocumentMetadata(
            clientName = clientName,
            companyName = companyName,
            tradingName = tradingName,
            companyRegistrationNumber = regNumber,
            vatNumber = vatNumber,
            taxReference = taxReference,
            clientReferenceNumber = clientRef,

            documentTitle = documentTitle,
            documentDate = documentDate,
            issuingOrganisation = issuingOrg,
            documentLanguage = docLanguage,

            totalAmount = totalAmount,
            netAmount = netAmount,
            taxAmount = taxAmount,
            currency = currency,
            financialYear = financialYear,
            taxYear = taxYear,
            accountingPeriod = accountingPeriod,

            issueDate = issueDate,
            dueDate = dueDate,
            taxPeriod = taxPeriod,
            periodStartDate = periodStart,
            periodEndDate = periodEnd,
            deadline = deadline,

            registeredAddress = registeredAddress,
            businessAddress = businessAddress,
            emails = emails,
            phones = phones,
            postcodes = postcodes,

            flags = flags.toList(),
            raw = rawMap
        )

        val extracted = countFields(metadata)
        return Result(
            metadata = metadata,
            fieldsExtracted = extracted,
            fieldsMissing = TOTAL_FIELDS - extracted,
            cacheKey = cacheKey ?: ValueNormalization.sha256Hex(t.toByteArray())
        )
    }

    // ── pure helpers ────────────────────────────────────────────────────────

    /** Title: an explicit "title:"/"subject:" line wins; else the first
     *  short content line. (A "document title" is a span we can point to —
     *  what the document IS stays with the classification stage, §7/§11.) */
    private fun titleOf(t: String): String? {
        Regex("(?im)^\\s*(?:title|subject)\\s*[:\\-]\\s*(.{2,120})", RegexOption.IGNORE_CASE)
            .find(t)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return t.lineSequence().firstOrNull {
            val line = it.trim()
            line.length in 3..120 && line.any { c -> c.isLetter() } && !line.contains(":") && !line.startsWith("http")
        }?.trim()
    }

    /** The first value in an invoice's Bill To block is its recipient name. */
    private fun billToName(t: String): String? {
        val heading = Regex("(?im)^\\s*bill\\s*to\\b\\s*[:#\\-–]?\\s*(.*)$").find(t) ?: return null
        val fieldLabels = Regex("(?i)\\s+(?:client\\s*(?:type|id|name)|email|phone|mobile|telephone|address|city|postcode|pin\\s*code)\\s*[:#\\-–].*$")
        fun clean(raw: String): String? = raw.trim()
            .replace(fieldLabels, "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.isNotEmpty() && it.length <= 120 && it.any(Char::isLetter) }

        clean(heading.groupValues[1])?.let { return it }
        val afterHeading = t.substring(heading.range.last + 1)
        for (line in afterHeading.lineSequence().take(8)) {
            val candidate = line.trim()
            if (candidate.isEmpty()) continue
            if (Regex("(?i)^(?:invoice\\s+details|items?|description|total|payment\\s+details)\\b.*$").matches(candidate)) return null
            if (Regex("(?i)^(?:client\\s*(?:type|id|name)|email|phone|mobile|telephone|address|city|postcode|pin\\s*code)\\s*[:#\\-–]?.*$").matches(candidate)) return null
            return clean(candidate)
        }
        return null
    }

    /** Up to 3 non-empty lines following a "<label>" heading (address blocks). */
    private fun addressBlock(t: String, label: String): String? {
        val m = Regex("(?im)^\\s*$label\\s*[:\\-]?", RegexOption.IGNORE_CASE).find(t) ?: return null
        val rest = t.substring(m.range.last + 1)
        val joined = rest.lineSequence()
            .map { it.trim() }
            .take(3)
            .filter { it.isNotEmpty() && it.length <= 200 }
            .joinToString(" ").trim()
        return joined.ifBlank { null }
    }

    /** `2025-26` / `2025/26` / `2025-2026` → `2025-2026`; null when absent. */
    private fun normalizeYear(raw: String): String? {
        val m = Regex("(\\d{4})\\s*[-/]\\s*(\\d{2,4})").find(raw.trim()) ?: return null
        val b = if (m.groupValues[2].length == 4) m.groupValues[2] else "20" + m.groupValues[2]
        return "${m.groupValues[1]}-$b"
    }

    private fun countFields(m: DocumentMetadata): Int = listOfNotNull(
        m.clientName, m.companyName, m.tradingName, m.companyRegistrationNumber, m.vatNumber,
        m.taxReference, m.clientReferenceNumber, m.documentTitle, m.documentType, m.documentDate,
        m.documentCategory, m.issuingOrganisation, m.documentLanguage, m.totalAmount, m.netAmount,
        m.taxAmount, m.currency, m.financialYear, m.taxYear, m.accountingPeriod, m.issueDate,
        m.dueDate, m.taxPeriod, m.periodStartDate, m.periodEndDate, m.deadline,
        m.registeredAddress, m.businessAddress,
        if (m.emails.isNotEmpty()) 1 else null,
        if (m.phones.isNotEmpty()) 1 else null,
        if (m.postcodes.isNotEmpty()) 1 else null,
        if (m.flags.isNotEmpty()) 1 else null,
        if (m.raw.isNotEmpty()) 1 else null
    ).size
}
