package com.haawks.capture.matching

import com.haawks.capture.config.ClientMatchingProperties

/**
 * The layered client-matching engine.
 *
 * PURE / stateless: given the extracted entities, the candidate clients of ONE
 * (tenant, firm) and the documented [ClientMatchingProperties], it returns a
 * [ClientMatchResult]. No DB access, no network.
 *
 * Multi-criteria scoring (replaces the old exact-match shortcut):
 *
 *  Each evidence criterion is scored independently. Exact match against the
 *  candidate → the configured weight is added; mismatch or missing → 0.
 *  The maximum score is 1.0 (all present criteria match the SAME client).
 *
 *  Criterion weights (sum to 1.0):
 *    clientName / companyName  30%  — extracted identity name exact-literal match
 *                                         (both fields check the same ClientRecord.name;
 *                                         together they form the single "name" criterion)
 *    clientReferenceNumber     25%  — exact reference / registration match
 *    clientFileId              20%  — the document was captured in this client's file
 *    email                     15%  — any extracted email matches the client
 *    postcode                  10%  — any extracted postcode matches the client
 *
 *  clientName vs companyName: both map to the same [ClientRecord.name] field
 *  (the stored identity is one row per client with one name). If either field
 *  exact-matches the client name, the combined name criterion fires for 0.30.
 *
 *  Decision tree:
 *   1. No candidates → UNMATCHED
 *   2. Conflict (criteria point at different clients) → AMBIGUOUS
 *   3. Score = 1.0 (all present criteria match the same client) → MATCHED
 *   4. Score < 1.0, any viable candidate → REVIEW_REQUIRED
 *   5. No viable candidate → UNMATCHED
 *
 *  Owner-anchor (client file context): the document's captured client file
 *  owner is scored like any other criterion (weightClientFileId). A mismatch
 *  between the file owner and other criteria triggers the conflict rule (2).
 */
object ClientMatcher {

    /** The extracted entities the matcher may use (null = absent in the doc). */
    data class ExtractedEntities(
        val clientName: String? = null,
        val companyName: String? = null,
        val companyRegistrationNumber: String? = null,
        val clientReferenceNumber: String? = null,
        val postcodes: List<String> = emptyList(),
        val emails: List<String> = emptyList(),
        val phones: List<String> = emptyList()
    )

    fun match(
        entities: ExtractedEntities,
        candidates: List<ClientRecord>,
        props: ClientMatchingProperties,
        /** `client_files.client_id` of the file this document was captured in, when known. */
        owningClientId: String? = null
    ): ClientMatchResult {
        if (candidates.isEmpty()) {
            return ClientMatchResult(
                status = ClientMatchingStatus.UNMATCHED,
                reasons = listOf("NO_CANDIDATES: no live clients in this firm (firm-scoped; new clients are never created)")
            )
        }

        // ── Pre-normalise evidence ─────────────────────────────────────────
        val normRef = entities.clientReferenceNumber?.let(NameSimilarity::normalizeReference)?.takeIf { it.isNotEmpty() }
        val normReg = entities.companyRegistrationNumber?.let(NameSimilarity::normalizeRegistration)?.takeIf { it.isNotEmpty() }
        val normNames = listOfNotNull(entities.companyName, entities.clientName)
            .map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val postcodes = entities.postcodes.map(NameSimilarity::normalizePostcode).toSet()
        val emails = entities.emails.map(NameSimilarity::normalizeEmail).toSet()

        // ── Per-criterion exact hits ───────────────────────────────────────
        val nameHits = mutableMapOf<String, MutableList<ClientRecord>>()
        val refHits = mutableMapOf<String, MutableList<ClientRecord>>()
        val emailHits = mutableMapOf<String, MutableList<ClientRecord>>()
        val pcHits = mutableMapOf<String, MutableList<ClientRecord>>()
        val fileIdHits = mutableMapOf<String, MutableList<ClientRecord>>()

        fun recordHit(map: MutableMap<String, MutableList<ClientRecord>>, key: String, c: ClientRecord) {
            map.getOrPut(key) { mutableListOf() }.add(c)
        }

        // Name criterion: clientName or companyName (both map to ClientRecord.name).
        if (normNames.isNotEmpty()) {
            candidates.forEach { c ->
                val cName = c.name.trim()
                if (normNames.any { NameSimilarity.namesEqual(it, cName) }) {
                    recordHit(nameHits, cName.lowercase(), c)
                }
            }
        }

        // Reference/registration criterion (combined — same identifier tier, shared weight).
        if (normRef != null) {
            candidates.forEach { c ->
                val cRef = c.clientReference?.let(NameSimilarity::normalizeReference)
                if (cRef != null && cRef == normRef) {
                    recordHit(refHits, normRef, c)
                }
            }
        }
        if (normReg != null) {
            candidates.forEach { c ->
                val cReg = c.registrationNumber?.let(NameSimilarity::normalizeRegistration)
                if (cReg != null && cReg == normReg) {
                    recordHit(refHits, normReg, c)
                }
            }
        }

        // Email criterion.
        if (emails.isNotEmpty()) {
            candidates.forEach { c ->
                c.emails.forEach { ce ->
                    val normCe = NameSimilarity.normalizeEmail(ce)
                    if (emails.contains(normCe)) {
                        recordHit(emailHits, normCe, c)
                    }
                }
            }
        }

        // Postcode criterion.
        if (postcodes.isNotEmpty()) {
            candidates.forEach { c ->
                c.postcode?.let { cp ->
                    val normCp = NameSimilarity.normalizePostcode(cp)
                    if (postcodes.contains(normCp)) {
                        recordHit(pcHits, normCp, c)
                    }
                }
            }
        }

        // Client file ID criterion — the owning file's client.
        val fileOwner: ClientRecord? = owningClientId?.let { id -> candidates.firstOrNull { it.id == id } }
        if (fileOwner != null) {
            recordHit(fileIdHits, fileOwner.id, fileOwner)
        }

        // ── Conflict detection: any criterion hitting >1 distinct client → AMBIGUOUS ──
        val allHitMaps = listOf(nameHits, refHits, emailHits, pcHits, fileIdHits)
        val allClientsHit = allHitMaps.flatMap { it.values.flatten() }.distinct()
        if (allClientsHit.size > 1) {
            val conflictDetails = buildList {
                if (nameHits.keys.size > 1) add("name=${nameHits.keys.joinToString(",")}")
                if (refHits.keys.size > 1) add("reference=${refHits.keys.joinToString(",")}")
                if (emailHits.keys.size > 1) add("email=${emailHits.keys.joinToString(",")}")
                if (pcHits.keys.size > 1) add("postcode=${pcHits.keys.joinToString(",")}")
                if (fileIdHits.keys.size > 1) add("file=${fileIdHits.keys.joinToString(",")}")
            }.joinToString("; ")
            return ClientMatchResult(
                status = ClientMatchingStatus.AMBIGUOUS,
                candidates = allClientsHit,
                confidence = 0.0,
                reasons = listOf(
                    "CONFLICTING_EVIDENCE: criteria point at different clients ($conflictDetails) — " +
                        "no arbitrary pick; a reviewer selects"
                )
            )
        }

        // ── Score per candidate ────────────────────────────────────────────
        val scored = candidates.map { c ->
            var score = 0.0
            val matchedFields = mutableListOf<String>()

            // Name criterion (clientName + companyName, combined weight 0.30).
            val nameMatch = nameHits.values.any { hits -> hits.any { it.id == c.id } }
            if (nameMatch) { score += props.weightClientName; matchedFields.add("clientName") }

            // Reference/registration criterion (weight 0.25).
            val refMatch = refHits.values.any { hits -> hits.any { it.id == c.id } }
            if (refMatch) { score += props.weightClientReference; matchedFields.add("clientReference") }

            // Client file ID criterion (weight 0.20).
            val fileMatch = fileIdHits.values.any { hits -> hits.any { it.id == c.id } }
            if (fileMatch) { score += props.weightClientFileId; matchedFields.add("clientFileId") }

            // Email criterion (weight 0.15).
            val emailMatch = emailHits.values.any { hits -> hits.any { it.id == c.id } }
            if (emailMatch) { score += props.weightEmail; matchedFields.add("email") }

            // Postcode criterion (weight 0.10).
            val pcMatch = pcHits.values.any { hits -> hits.any { it.id == c.id } }
            if (pcMatch) { score += props.weightPostcode; matchedFields.add("postcode") }

            Scored(c, round2(score.coerceAtMost(1.0)), matchedFields)
        }

        // ── Viable filter: at least one criterion hit ──────────────────────
        val viable = scored.filter { it.score > 0 }.sortedByDescending { it.score }

        return when {
            viable.isEmpty() -> {
                val missing = buildList {
                    if (normNames.isEmpty()) add("name")
                    if (normRef == null && normReg == null) add("reference")
                    if (emails.isEmpty()) add("email")
                    if (postcodes.isEmpty()) add("postcode")
                    if (owningClientId == null) add("file")
                }
                ClientMatchResult(
                    status = ClientMatchingStatus.UNMATCHED,
                    reasons = listOf(
                        "NO_MATCH: no candidate received any matching score " +
                            "(missing evidence: ${missing.joinToString(", ")}); " +
                            "the document needs at least one corroborating identity field"
                    )
                )
            }

            viable.size > 1 -> {
                val names = viable.map { it.client.name + " (" + it.score + ")" }.joinToString(" vs ")
                ClientMatchResult(
                    status = ClientMatchingStatus.AMBIGUOUS,
                    candidates = viable.map { it.client },
                    confidence = 0.0,
                    reasons = listOf(
                        "MULTIPLE_CANDIDATES: " + viable.size + " clients received non-zero scores — " +
                            names + " — no arbitrary pick; a reviewer selects"
                    )
                )
            }

            viable.size == 1 -> {
                val s = viable.first()
                when {
                    s.score >= 1.0 -> ClientMatchResult(
                        status = ClientMatchingStatus.MATCHED,
                        candidate = s.client,
                        matchedFields = s.matchedFields,
                        confidence = s.score,
                        reasons = listOf(
                            "MULTI_CRITERIA_MATCH: " + s.client.name + " scored " + s.score +
                                " (all present criteria match: " + s.matchedFields.joinToString(", ") + ")"
                        )
                    )
                    else -> ClientMatchResult(
                        status = ClientMatchingStatus.REVIEW_REQUIRED,
                        candidate = s.client,
                        matchedFields = s.matchedFields,
                        confidence = s.score,
                        reasons = listOf(
                            "PARTIAL_MATCH: " + s.client.name + " scored " + s.score +
                                " — below the 1.0 auto-file threshold; a human confirms"
                        )
                    )
                }
            }

            else -> ClientMatchResult(
                status = ClientMatchingStatus.UNMATCHED,
                reasons = listOf("NO_MATCH: no candidate received a non-zero score")
            )
        }
    }

    data class Scored(val client: ClientRecord, val score: Double, val matchedFields: List<String>)

    private fun round2(x: Double): Double = Math.round(x * 100.0) / 100.0
}
