package com.haawks.capture.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Client-matching tunables (`haawks.capture.matching.*`).
 *
 * Multi-criteria scoring (sprint 4 strict matching update):
 *
 *  Five independent criteria are evaluated for every document. Each criterion
 *  is binary (match / no-match); an exact match awards the full configured
 *  weight, a mismatch or missing field awards 0. The weights sum to 1.0.
 *
 *  clientName and companyName both map to the same [ClientRecord.name] field
 *  (one identity name per client row), so they share the combined weight of 0.30.
 *
 *    clientName / companyName  30%  — extracted identity name exact-literal match
 *    clientReferenceNumber     25%  — extracted reference / registration exact match
 *    clientFileId              20%  — the document was captured in this client's file
 *    email                     15%  — any extracted email matches the client
 *    postcode                  10%  — any extracted postcode matches the client
 *
 *  Auto-filing requires score = 1.0 (all present criteria agree on the same
 *  client, no conflicts, no missing mandatory fields). Any score < 1.0 is
 *  REVIEW_REQUIRED. A conflict (criteria point at different clients) is
 *  AMBIGUOUS. The matcher never invents missing evidence.
 */
@ConfigurationProperties(prefix = "haawks.capture.matching")
data class ClientMatchingProperties(
    /** Minimum required score for any viable candidate (default 0.0). */
    val minViableScore: Double = 0.0,
    /** Client name criterion weight (clientName + companyName combined). */
    val weightClientName: Double = 0.30,
    /** Client reference / registration number criterion weight. */
    val weightClientReference: Double = 0.25,
    /** Client file ownership criterion weight. */
    val weightClientFileId: Double = 0.20,
    /** Email address criterion weight. */
    val weightEmail: Double = 0.15,
    /** Postcode criterion weight. */
    val weightPostcode: Double = 0.10
)
