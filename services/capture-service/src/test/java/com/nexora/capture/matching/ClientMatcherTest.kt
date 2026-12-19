package com.nexora.capture.matching

import com.nexora.capture.config.ClientMatchingProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Client-matching unit tests against the multi-criteria [ClientMatcher].
 *
 * Five independent binary criteria (sum to 1.0):
 *   clientName / companyName  30%  — both map to ClientRecord.name; either
 *                                     extracted field exact-matches → 0.30
 *   clientReferenceNumber     25%  — reference or registration exact match
 *   clientFileId              20%  — document captured in this client's file
 *   email                     15%  — any extracted email matches the client
 *   postcode                  10%  — any extracted postcode matches the client
 *
 * Score = 1.0 → MATCHED (all present criteria agree on the same client).
 * Score < 1.0 with a viable candidate → REVIEW_REQUIRED.
 * Criteria point at different clients → AMBIGUOUS.
 * No viable candidate → UNMATCHED.
 *
 * A document is NEVER automatically filed based on a single exact match.
 */
class ClientMatcherTest {

    private val props = ClientMatchingProperties() // documented defaults

    private fun c(id: String, name: String, postcode: String? = null,
                  emails: List<String> = emptyList(), reg: String? = null, ref: String? = null) =
        ClientRecord(id, name, "LIMITED_COMPANY", postcode, emails, reg, ref)

    private fun e(clientName: String? = null, companyName: String? = null, reg: String? = null, ref: String? = null,
                 postcodes: List<String> = emptyList(), emails: List<String> = emptyList()) =
        ClientMatcher.ExtractedEntities(
            clientName = clientName, companyName = companyName,
            companyRegistrationNumber = reg, clientReferenceNumber = ref,
            postcodes = postcodes, emails = emails
        )

    private fun match(entities: ClientMatcher.ExtractedEntities, candidates: List<ClientRecord>,
                      owner: String? = null) =
        ClientMatcher.match(entities, candidates, props, owner)

    // ── Exact client reference ────────────────────────────────────────────

    @Test
    fun `exact client reference matches (case-insensitive alphanumeric)`() {
        val me = c("C1", "Client A", ref = "ACC-2026/014")
        val other = c("C2", "Client B", ref = "ACC-2026/015")
        val r = match(e(ref = "acc-2026/014"), listOf(me, other))
        // Reference alone = 0.25 < 1.0 → REVIEW_REQUIRED (no auto-file on a single field)
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(0.25, r.confidence)
        assertTrue(r.matchedFields.contains("clientReference"))
    }

    // ── Exact registration number ─────────────────────────────────────────

    @Test
    fun `exact registration number matches, leading zeros preserved`() {
        val me = c("C1", "ABC Limited", reg = "000456789")
        val other = c("C2", "Other Ltd", reg = "000456790")
        val r = match(e(reg = "000456789"), listOf(me, other))
        // Registration number alone = 0.25 < 1.0 → REVIEW_REQUIRED
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(0.25, r.confidence)
        assertTrue(r.matchedFields.contains("clientReference"))
    }

    @Test
    fun `registration number digits-only compare (spaces are ignored)`() {
        val me = c("C1", "ABC", reg = " 456 789 ")
        val r = match(e(reg = "456789"), listOf(me))
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals(0.25, r.confidence)
    }

    // ── Exact client name ─────────────────────────────────────────────────

    @Test
    fun `exact client name (customer-name label) matches case-insensitively`() {
        val ram = c("C1", "ram")
        val r = matchClientName("Ram", listOf(ram))
        // clientName alone = 0.30 < 1.0 → REVIEW_REQUIRED (never auto-file on a single field)
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(0.30, r.confidence)
        assertTrue(r.matchedFields.contains("clientName"))
    }

    // ── Exact company name ────────────────────────────────────────────────

    @Test
    fun `exact company name matches`() {
        val me = c("C1", "ABC Limited", postcode = "W1A 1AA", emails = listOf("accounts@abc.co.uk"))
        val r = match(e(companyName = "ABC Limited", postcodes = listOf("W1A 1AA"), emails = listOf("accounts@abc.co.uk")), listOf(me))
        // companyName 0.30 + postcode 0.10 + email 0.15 = 0.55 < 1.0 → REVIEW_REQUIRED
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(0.55, r.confidence)
        assertTrue(r.matchedFields.contains("clientName"))
        assertTrue(r.matchedFields.contains("postcode"))
        assertTrue(r.matchedFields.contains("email"))
    }

    // ── Name normalization ────────────────────────────────────────────────

    @Test
    fun `normalized name match handles the legal-suffix spelling variation`() {
        // "ABC Ltd" vs client "ABC LIMITED": after normalization both are "ABC"
        // → name criterion fires (exact after normalization).
        val me = c("C1", "ABC LIMITED", postcode = "SW1A 1AA", emails = listOf("accounts@abc.com"))
        val r = match(e(companyName = "ABC Ltd", postcodes = listOf("SW1A 1AA"), emails = listOf("accounts@abc.com")), listOf(me))
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals(0.55, r.confidence) // name 0.30 + postcode 0.10 + email 0.15
    }

    // ── Partial / non-exact names ─────────────────────────────────────────

    @Test
    fun `a 1-letter typo name alone is NOT auto-matched`() {
        // "JON SMITH" vs "JOHN SMITH": not a literal exact match after normalization,
        // so no criterion fires → UNMATCHED (no invented confidence).
        val me = c("C1", "JOHN SMITH")
        val r = match(e(clientName = "JON SMITH"), listOf(me))
        assertEquals(ClientMatchingStatus.UNMATCHED, r.status)
        assertEquals(0.0, r.confidence)
    }

    @Test
    fun `a below-floor name with no corroboration is UNMATCHED`() {
        val me = c("C1", "JOHN BELL")
        val r = match(e(clientName = "JON SMITH"), listOf(me))
        assertEquals(ClientMatchingStatus.UNMATCHED, r.status)
    }

    // ── Similar names without exact match → UNMATCHED ────────────────────

    @Test
    fun `a similar name plus a single email stays REVIEW, not MATCHED`() {
        // "Viyam" exact-matches clientName → 0.30 name + 0.15 email = 0.45
        val me = c("C1", "Viyam Ltd", emails = listOf("viyam@example.com"))
        val r = match(
            e(clientName = "Viyam", emails = listOf("viyam@example.com")),
            listOf(me)
        )
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status, "name 0.30 + email 0.15 = 0.45 < 1.0")
        assertEquals(0.45, r.confidence)
    }

    @Test
    fun `a similar name plus a single postcode stays REVIEW, not MATCHED`() {
        val me = c("C1", "Viyam Ltd", postcode = "EXI321")
        val r = match(
            e(clientName = "Viyam", postcodes = listOf("EXI321")),
            listOf(me)
        )
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status, "name 0.30 + postcode 0.10 = 0.40 < 1.0")
        assertEquals(0.40, r.confidence)
    }

    @Test
    fun `a name plus postcode plus email reaches REVIEW, never MATCHED without all criteria`() {
        val me = c("C1", "Viyam Ltd", postcode = "EXI321", emails = listOf("viyam@example.com"))
        val r = match(
            e(clientName = "Viyam", postcodes = listOf("EXI321"), emails = listOf("viyam@example.com")),
            listOf(me)
        )
        // clientName 0.30 + postcode 0.10 + email 0.15 = 0.55 < 1.0 → REVIEW_REQUIRED
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status, "0.30+0.10+0.15=0.55 < 1.0")
        assertEquals(0.55, r.confidence)
    }

    // ── Conflict detection ────────────────────────────────────────────────

    @Test
    fun `two clients with the same registration number is AMBIGUOUS`() {
        val a = c("C1", "ABC", reg = "11112222")
        val b = c("C2", "ABC Two", reg = "11112222")
        val r = match(e(reg = "11112222"), listOf(a, b))
        assertEquals(ClientMatchingStatus.AMBIGUOUS, r.status)
        assertEquals(2, r.candidates.size)
        assertTrue(r.reasons.first().contains("CONFLICTING_EVIDENCE"))
    }

    @Test
    fun `two clients with the same name is AMBIGUOUS`() {
        val a = c("C1", "ABC Ltd")
        val b = c("C2", "ABC Ltd")
        val r = match(e(clientName = "ABC Ltd"), listOf(a, b))
        assertEquals(ClientMatchingStatus.AMBIGUOUS, r.status)
        assertEquals(2, r.candidates.size)
    }

    @Test
    fun `an owning file conflicts with an exact identifier for another client → AMBIGUOUS`() {
        // File criterion → C1 (owner), registration criterion → C2.
        val owner = c("C1", "ABC Limited")
        val other = c("C2", "Other Ltd", reg = "99990000")
        val r = match(e(reg = "99990000"), listOf(owner, other), owner = "C1")
        assertEquals(ClientMatchingStatus.AMBIGUOUS, r.status)
        assertEquals(2, r.candidates.size)
        assertTrue(r.reasons.first().contains("CONFLICTING_EVIDENCE"))
    }

    @Test
    fun `an owning file whose name exactly names another client is AMBIGUOUS`() {
        // File criterion → C1 (owner), name criterion → C2 (exact name "Shyam"):
        val owner = c("C1", "Viyam")
        val other = c("C2", "Shyam")
        val r = matchClientName("Shyam", listOf(owner, other), owner = "C1")
        assertEquals(ClientMatchingStatus.AMBIGUOUS, r.status)
        assertTrue(r.reasons.first().contains("CONFLICTING_EVIDENCE"))
    }

    // ── Owning client file criterion ──────────────────────────────────────

    @Test
    fun `an owning client file anchors the match when names agree`() {
        // File owner C1 matches "ABC Ltd" exactly (namesEqual normalizes legal suffixes).
        // name 0.30 + fileId 0.20 + postcode 0.10 = 0.60 → REVIEW_REQUIRED
        val owner = c("C1", "ABC Limited", postcode = "W1A 1AA")
        val r = match(e(clientName = "ABC Ltd", postcodes = listOf("W1A 1AA")), listOf(owner), owner = "C1")
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(0.60, r.confidence)
        assertTrue(r.matchedFields.contains("clientName"))
        assertTrue(r.matchedFields.contains("clientFileId"))
        assertTrue(r.matchedFields.contains("postcode"))
    }

    @Test
    fun `owner-anchored capture with a corroborating name is REVIEW_REQUIRED`() {
        val owner = c("C1", "Viyam", postcode = "EXI321")
        val r = matchClientName("Viyam", listOf(owner), owner = "C1")
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertTrue(r.matchedFields.contains("clientFileId"))
    }

    @Test
    fun `an owning file with an unrelated extracted name is REVIEW_REQUIRED`() {
        // File criterion hits C1; name criterion hits nobody → only fileId scores.
        val owner = c("C1", "ABC Limited")
        val supplier = c("C2", "XYZ Suppliers")
        val r = match(e(clientName = "XYZ Supplier Co"), listOf(owner, supplier), owner = "C1")
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(0.20, r.confidence)
    }

    // ── Full criteria match → MATCHED ─────────────────────────────────────

    @Test
    fun `all five criteria match the same client`() {
        val me = c("C1", "ABC Limited", postcode = "W1A 1AA",
            emails = listOf("accounts@abc.co.uk"), ref = "ABC-REF")
        val r = match(
            e(
                clientName = "ABC Limited",
                companyName = "ABC Limited",
                ref = "ABC-REF",
                postcodes = listOf("W1A 1AA"),
                emails = listOf("accounts@abc.co.uk")
            ),
            listOf(me),
            owner = "C1"  // fileId criterion fires too
        )
        assertEquals(ClientMatchingStatus.MATCHED, r.status)
        assertEquals("C1", r.candidate?.id)
        assertEquals(1.0, r.confidence)
    }

    // ── No match / missing evidence ───────────────────────────────────────

    @Test
    fun `no candidate client yields UNMATCHED`() {
        val r = match(e(clientName = "Nobody Ltd"), emptyList())
        assertEquals(ClientMatchingStatus.UNMATCHED, r.status)
        assertTrue(r.reasons.first().contains("NO_CANDIDATES"))
    }

    @Test
    fun `unrelated name with no shared evidence yields UNMATCHED`() {
        val r = match(e(clientName = "XYZ Traders"), listOf(c("C1", "ABC Limited", postcode = "W1A 1AA")))
        assertEquals(ClientMatchingStatus.UNMATCHED, r.status)
        assertTrue(r.reasons.first().contains("NO_MATCH"))
    }

    @Test
    fun `missing extracted metadata yields UNMATCHED`() {
        val r = match(e(), listOf(c("C1", "ABC Limited")))
        assertEquals(ClientMatchingStatus.UNMATCHED, r.status)
        assertNull(r.candidate)
        assertEquals(0.0, r.confidence)
    }

    @Test
    fun `registration and reference layers are skipped when evidence is absent`() {
        val me = c("C1", "ABC Limited", reg = "11112222")
        val r = match(e(clientName = "ABC Limited"), listOf(me))
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals(0.30, r.confidence)
        assertTrue(r.matchedFields.contains("clientName"))
    }

    // ── Vendor-vs-customer ────────────────────────────────────────────────

    @Test
    fun `vendor name never matches the billed client, only the customer name does`() {
        val vendor = c("V1", "Evergreen Utilities")
        val ram = c("R1", "ram")
        val r = ClientMatcher.match(
            ClientMatcher.ExtractedEntities(clientName = "Ram"),
            listOf(vendor, ram), props
        )
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status)
        assertEquals("R1", r.candidate?.id, "the customer is the client, not the issuer")
        assertEquals(0.30, r.confidence)
    }

    // ── Ram_Bill live scenario ────────────────────────────────────────────

    @Test
    fun `Ram_Bill identity (customer-name) resolves to the firm's ram client`() {
        // Live Ram_Bill: "Customer name / Ram" extracts clientName = "Ram".
        // The firm's client is literally "ram". Exact name match → 0.30 score.
        // "RAM0001" has no stored reference match → no contribution.
        val ram = c("R1", "ram")
        val others = listOf(
            c("L1", "lalipi", postcode = "747112", emails = listOf("lalipi5658@epaiy.com")),
            c("N1", "nanake", postcode = "SW1A 1AA", emails = listOf("nanake5737@dcodesign.com")),
        )
        val r = ClientMatcher.match(
            ClientMatcher.ExtractedEntities(clientName = "Ram", clientReferenceNumber = "RAM0001"),
            listOf(ram) + others, props
        )
        assertEquals(ClientMatchingStatus.REVIEW_REQUIRED, r.status,
            "an exact name alone is 0.30 — no single field auto-files; a staff member confirms")
        assertEquals("R1", r.candidate?.id)
        assertEquals(0.30, r.confidence)
        assertTrue(r.matchedFields.contains("clientName"))
    }

    // ── Helper ────────────────────────────────────────────────────────────

    private fun matchClientName(clientName: String?, candidates: List<ClientRecord>,
                                owner: String? = null) =
        ClientMatcher.match(
            ClientMatcher.ExtractedEntities(clientName = clientName),
            candidates, props, owner
        )

    // ── Name similarity helpers ───────────────────────────────────────────

    @Test
    fun `name similarity helper handles case, punctuation and legal suffixes`() {
        assertEquals(true, NameSimilarity.namesEqual("abc ltd", "ABC LIMITED"))
        assertEquals(true, NameSimilarity.namesEqual("Smith & Co LLP", "Smith Co"))
        assertTrue(NameSimilarity.similarity("John Smith", "JOHN SMITH") == 1.0)
        assertTrue(NameSimilarity.similarity("John Smith", "Jane Smith") < 1.0)
    }

    @Test
    fun `postcode and email normalisation ignores spaces and case`() {
        assertEquals(NameSimilarity.normalizePostcode("W1A 1AA"), NameSimilarity.normalizePostcode("w1a1aa"))
        assertEquals(NameSimilarity.normalizeEmail("A@B.co"), NameSimilarity.normalizeEmail("a@b.CO"))
    }
}
