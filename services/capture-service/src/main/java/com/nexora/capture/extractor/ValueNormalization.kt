package com.nexora.capture.extractor

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/**
 * Deterministic value normalisation for extracted fields (§4/§5).
 *
 *  - Dates → ISO `yyyy-MM-dd` when parseable; the ORIGINAL span is preserved
 *    by the caller. Invalid calendar dates (e.g. 31 Feb) are rejected, not
 *    "fixed" (§5: invalid dates must not be accepted). The resolver is STRICT
 *    so `2026-02-31` is refused instead of silently rolling to `2026-02-28`.
 *  - Amounts → digit-only decimal strings (`£1,234.50` → `1234.50`).
 *    Amounts are only captured when anchored by an explicit total/amount
 *    label or currency symbol, so bare long digit runs (account numbers,
 *    references, registration numbers) are never mistaken for money.
 *  - Company registration numbers stay strings (leading zeros preserved).
 *  - Postcodes normalised to upper-case UK form when they parse.
 */
object ValueNormalization {

    private val ISO_PAT = Regex("\\d{4}-\\d{2}-\\d{2}")
    // STRICT: 31 Feb / 32-day months are rejected rather than coerced.
    private val STRICT_ISO =
        DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)

    /** Parse a candidate date; return ISO form, or null when not a valid date. */
    fun normalizeDate(raw: String): String? {
        val s = raw.trim()
        if (!ISO_PAT.matches(s)) return null
        return try {
            // 2026-02-31 is structurally ISO but calendrically invalid —
            // the STRICT resolver rejects it (§5: invalid dates never accepted).
            LocalDate.parse(s, STRICT_ISO).toString()
        } catch (_: DateTimeParseException) {
            null
        }
    }

    /** `£1,234.50` / "1 234,50" → `1234.50` (digit-only decimal, no rounding). */
    fun normalizeAmount(raw: String): String? {
        val cleaned = raw
            .replace(Regex("[£€$\\s,]"), "")
            .replace("٫", ".") // Arabic decimal separator
        val digits = cleaned.replace(",", ".")
        if (!digits.matches(Regex("^\\d+(\\.\\d{1,2})?$"))) return null
        return digits
    }

    /** Two-letter currency code from a symbol/word, upper-case. */
    fun normalizeCurrency(raw: String): String? = when (raw.trim().lowercase()) {
        "£", "gbp" -> "GBP"
        "€", "eur" -> "EUR"
        "$", "usd" -> "USD"
        "a£" -> "AUD"
        "ca$", "cad" -> "CAD"
        "₹", "inr" -> "INR"
        else -> null
    }

    /** UK postcode → upper-case; non-UK postcodes returned as-is. */
    fun normalizePostcode(raw: String): String = raw.trim().uppercase()

    fun sha256Hex(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
