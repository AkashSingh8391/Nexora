package com.haawks.capture.matching

/**
 * Deterministic, dependency-free name comparison (§4 "Handle spelling
 * variations carefully"; "no invented confidence thresholds" — the threshold
 * lives in [com.haawks.capture.config.ClientMatchingProperties]).
 *
 *  - [normalizeName] upper-cases, drops punctuation, collapses whitespace and
 *    strips a trailing legal-form suffix (LTD / LIMITED / PLC / LLP / LLC …)
 *    so "ABC Ltd" ≈ "ABC LIMITED" (the two most common spelling variants).
 *  - [similarity] is a Levenshtein ratio in 0..1: 1.0 identical, 0.0 no
 *    common letters. Exact-equality layers use [equals] (case-insensitive),
 *    this ratio is the normalized/variation layer.
 */
object NameSimilarity {

    /**
     * Trailing legal-form tokens. Runs against the SPACE-COLLAPSED,
     * punctuation-stripped form, so every alternative starts with a literal
     * space — e.g. "SMITH & CO" must not match bare ` CO$` while still
     * stripping "SMITH CO". Stripped repeatedly until stable so layered
     * forms ("Smith & Co LLP" → "SMITH & CO" → "SMITH &" → "SMITH") all
     * collapse away; a dangling ampersand is removed too.
     */
    private val LEGAL_SUFFIX =
        Regex("( LTD| LIMITED| PLC| LLP| LLC| L\\s*\\.\\s*L\\s*\\.\\s*C\\s*\\.| INC| CO| & CO| &)$")

    /** "abc limited" → "ABC"; "Smith & Co LLP" → "SMITH"; "Smith Co" → "SMITH". */
    fun normalizeName(raw: String): String {
        var n = raw.uppercase()
            .replace(Regex("[^A-Z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        var prev = ""
        while (prev != n) {
            prev = n
            n = n.replace(LEGAL_SUFFIX, "").replace(Regex("\\s+"), " ").trim()
        }
        return n
    }

    /** Normalised exact equality — the §4 layer-4 "normalized name" test. */
    fun namesEqual(a: String, b: String): Boolean = normalizeName(a) == normalizeName(b)

    /**
     * Levenshtein similarity ratio of the two normalised names, 0.0..1.0.
     * "JOHN SMITH" vs "JON SMITH" → 0.888… (a 1-letter typo).
     */
    fun similarity(a: String, b: String): Double {
        val na = normalizeName(a)
        val nb = normalizeName(b)
        if (na.isEmpty() && nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        val dist = levenshtein(na, nb)
        return 1.0 - dist.toDouble() / maxOf(na.length, nb.length)
    }

    /** Classic two-row Levenshtein distance (names are short; O(n·m) is fine). */
    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    prev[j] + 1,          // deletion
                    curr[j - 1] + 1,     // insertion
                    prev[j - 1] + cost    // substitution
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    /**
     * Registration numbers compared as digits-only: "000456789" ==
     * "456789" only when the firm recorded them the same way — we keep
     * leading zeros on BOTH sides and compare raw digit runs, so a firm's
     * own "000456789" record still matches the document's "000456789" but
     * not a 7-digit "456789" (no invented padding/stripping, §5).
     */
    fun normalizeRegistration(raw: String): String = raw.filter { it.isDigit() }

    /** Client references: case-insensitive alphanumerics only ("ACC-2026/014" → "ACC2026014"). */
    fun normalizeReference(raw: String): String = raw.filter { it.isLetterOrDigit() }.uppercase()

    /** Postcodes: UK form — no spaces, upper-case ("W1A 1AA" == "W1A1AA"). */
    fun normalizePostcode(raw: String): String = raw.uppercase().replace(Regex("\\s+"), "")

    /** Emails: lower-case. */
    fun normalizeEmail(raw: String): String = raw.trim().lowercase()

    /** Phone comparison strips formatting and tolerates an optional country prefix. */
    fun normalizePhone(raw: String): String = raw.filter(Char::isDigit)

    fun phonesEqual(a: String, b: String): Boolean {
        val left = normalizePhone(a)
        val right = normalizePhone(b)
        return left.isNotEmpty() && right.isNotEmpty() &&
            (left == right || (left.length >= 10 && right.length >= 10 && left.takeLast(10) == right.takeLast(10)))
    }
}
