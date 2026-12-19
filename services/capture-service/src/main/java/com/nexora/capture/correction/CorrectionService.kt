package com.nexora.capture.correction

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.correction.CorrectionStore.CorrectionRow
import com.nexora.capture.domain.DocumentMetadata
import com.nexora.capture.review.ReviewAuditRecorder
import com.nexora.capture.review.ReviewAuthorization
import com.nexora.capture.review.UnauthorizedReviewerException
import com.nexora.capture.store.DocumentMetadataStore
import com.nexora.shared.tenant.TenantContext

/**
 * Staff metadata corrections (§2.B) — the append-only, versioned path.
 *
 * Invariants (§2):
 *  - The original extraction is NEVER overwritten: the corrected value is a
 *    NEW row in `document_corrections`; the original is read from the
 *    `document_metadata` snapshot and recorded on the row (§2.D "original
 *    value, corrected value, field name, staff ID, timestamp, reason").
 *  - No invented data: only fields that are real `document_metadata` keys
 *    are correctable; an empty value is rejected (§2 "do not invent
 *    missing data" — a correction may FILL an absent field, but the value
 *    is staff-supplied and the row records `original_value = null`).
 *  - Ownership first: the document must be a live row of the acting firm
 *    (fail-closed — a foreign document has no correction path).
 *
 * Every correction seals a `document_review.metadata_corrected` event into
 * the shared audit chain (§14 "corrections of metadata").
 *
 * Capability gate (D-010): correcting is a WRITE act — the acting staff
 * user must carry a review capability (`client_file:write` / `clients:write`
 * / `*`, same vocabulary the review-queue decision gate enforces) or the
 * correction is refused, the denial sealed as `document_review.denied`,
 * and [UnauthorizedReviewerException] is thrown (the REST facade maps it
 * to 403). Read-only reviewers may LIST and VIEW a document's correction
 * history — only the write path is gated, same as the queue's read/decide
 * split (§7 "validate reviewer permissions before approving or correcting").
 */
class CorrectionService(
    private val corrections: CorrectionStore,
    private val metadata: DocumentMetadataStore,
    private val audit: ReviewAuditRecorder,
    private val mapper: ObjectMapper,
    private val auth: ReviewAuthorization
) {
    /**
     * Correct one metadata field on a document (a NEW version; an unchanged
     * value is a no-op and returns the current latest row).
     *
     * @return the appended correction row (or the existing latest when the
     *   supplied value equals it — idempotent re-send, §7).
     */
    fun correctMetadata(
        tenantId: String, firmId: String, documentId: String,
        field: String, value: String, reason: String?,
        staffUserId: String
    ): CorrectionRow {
        require(field.isNotBlank()) { "correction field must be non-blank" }
        val normalized = value.trim()
        require(normalized.isNotEmpty()) {
            "correction value for '$field' is empty — corrections record data, they do not erase it " +
                "(clearing a field is out of scope; supply a value)"
        }
        requireKnownField(field)

        return withContext(tenantId, firmId) {
            // Capability gate FIRST (D-010): a write capability on the acting
            // user is required — fail-closed, denial sealed into the audit
            // chain — before any document access (same posture as
            // ReviewQueueService.requireDecide).
            requireDecider(tenantId, firmId, staffUserId)

            // Ownership FIRST (the same fail-closed posture as the confidence
            // stage): a document we do not own has no metadata and no
            // correction path.
            val doc = metadata.findDocument(documentId, firmId)
            requireNotNull(doc) {
                "document '$documentId' not found or not owned by this firm — no correction possible"
            }
            val snapshot = metadata.byDocument(documentId, tenantId, firmId)

            // Idempotent re-send: the latest correction already carries this
            // value → no new version (no duplicate records on retry, §7).
            val current = corrections.latest(documentId, field, tenantId, firmId)
            if (current != null && current.correctedValue == normalized) return current

            // The original value at correction time: the LATEST effective
            // value for this field (an earlier correction becomes "original"
            // for the next one — the chain is readable end-to-end), else the
            // extractor's value, else null (field absent → this correction
            // adds it, recorded honestly as original_value = null).
            val baseForOriginal = current?.correctedValue
                ?: snapshot?.let { it.metadata(mapper)?.jsonField(field) }
            val version = (current?.version ?: 0) + 1

            val row = corrections.append(
                documentId = documentId, tenantId = tenantId, firmId = firmId,
                field = field,
                originalValue = baseForOriginal,
                correctedValue = normalized,
                correctedBy = staffUserId,
                reason = reason,
                version = version
            )

            audit.record(
                action = ReviewAuditRecorder.Actions.METADATA_CORRECTED,
                resourceType = "document_metadata",
                details = mapOf(
                    "documentId" to documentId,
                    "firmId" to firmId,
                    "field" to field,
                    "originalValue" to baseForOriginal,
                    "correctedValue" to normalized,
                    "version" to row.version,
                    "reason" to reason
                ),
                actorUserId = staffUserId,
                resourceId = documentId
            )
            row
        }
    }

    /** The document's correction history, all fields, newest first (§2.D). */
    fun history(tenantId: String, firmId: String, documentId: String): List<CorrectionRow> =
        withContext(tenantId, firmId) { corrections.allForDocument(documentId, tenantId, firmId) }

    /**
     * The LATEST effective value of a field: newest correction wins, else
     * the extractor's value, else null. Filing uses this to resolve the
     * financial year (a correction of it overrides the extracted one).
     */
    fun effectiveValue(tenantId: String, firmId: String, documentId: String, field: String): String? =
        withContext(tenantId, firmId) {
            val corrected = corrections.latest(documentId, field, tenantId, firmId)
            corrected?.correctedValue
                ?: metadata.byDocument(documentId, tenantId, firmId)?.let {
                    it.metadata(mapper)?.let { m -> m.jsonField(field) }
                }
        }

    /**
     * Capability gate (D-010): a metadata correction is a WRITE act, so the
     * acting staff user must carry a review capability (`client_file:write`,
     * `clients:write`, or the `*` wildcard) — the same vocabulary
     * [ReviewQueueService] enforces on its decision path. A user without it
     * is refused fail-closed: the denial is sealed into the shared audit
     * chain while the tenant context is still bound (a "who tried what, and
     * was refused" record), then [UnauthorizedReviewerException] is thrown
     * so the REST facade can surface it as 403.
     *
     * Must be called with the acting tenant context bound (i.e. from inside
     * the [withContext] block) — [auth.canDecide] and [audit.record] both
     * read it.
     */
    private fun requireDecider(tenantId: String, firmId: String, userId: String) {
        val ok = auth.canDecide(userId, firmId)
        if (!ok) {
            audit.record(
                action = ReviewAuditRecorder.Actions.REVIEW_DENIED,
                resourceType = "permission",
                details = mapOf("op" to "correct", "userId" to userId, "firmId" to firmId),
                actorUserId = userId,
                resourceId = null
            )
            throw UnauthorizedReviewerException(userId)
        }
    }

    /**
     * Refuse to invent a correction target: only real `document_metadata`
     * JSON keys are correctable (the extractor's own vocabulary, §5 "null
     * means not found"). Anything else is rejected, not silently stored.
     */
    private fun requireKnownField(field: String) {
        require(field in KNOWN_METADATA_FIELDS) {
            "field '$field' is not a correctable document_metadata key " +
                "(known: ${KNOWN_METADATA_FIELDS.sorted().joinToString(" ")})"
        }
    }

    /**
     * Bind the acting tenant context for the scoped store calls, saving and
     * RESTORING the previous binding in the `finally` (not clearing it to
     * null). A rebind helper may be entered from ANOTHER already-bound
     * rebind on the same thread (e.g. FilingService.file → effectiveValue):
     * clearing unconditionally would wipe the outer context mid-operation,
     * making a later sibling store read fail closed. Restoring preserves
     * it; a fresh (unbound) call still ends cleared.
     */
    private inline fun <T> withContext(tenantId: String, firmId: String, block: () -> T): T {
        val prevTenant = TenantContext.tenantId()
        val prevFirm = TenantContext.firmId()
        TenantContext.set(tenantId, firmId)
        return try {
            block()
        } finally {
            if (prevTenant == null) TenantContext.clear()
            else TenantContext.set(prevTenant, prevFirm)
        }
    }

    companion object {
        /**
         * The correctable field vocabulary — the SCALAR + list JSON keys of
         * [DocumentMetadata] that a staff member may correct (§2.B: names,
         * registration/client reference, title, date, financial year, tax
         * period, amount, currency, address, postcode). Explicit, so a typo
         * in a correction request is rejected (the §2 "validate" path), not
         * silently stored. Pipeline-owned fields (documentType /
         * documentCategory / the extractor flags / raw) are NOT here —
         * classification corrections live on the review-queue row instead.
         */
        val KNOWN_METADATA_FIELDS: Set<String> = setOf(
            // names / numbers
            "clientName", "companyName", "tradingName",
            "companyRegistrationNumber", "vatNumber", "taxReference",
            "clientReferenceNumber",
            // title / date
            "documentTitle", "documentDate",
            // amounts / currency
            "totalAmount", "netAmount", "taxAmount", "currency",
            // financial / tax period
            "financialYear", "taxYear", "accountingPeriod", "taxPeriod",
            "issueDate", "dueDate", "periodStartDate", "periodEndDate", "deadline",
            // address / contacts (lists are corrected in their JSON form)
            "registeredAddress", "businessAddress",
            "postcodes", "emails", "phones"
        )

    }

    /** Read one [DocumentMetadata] JSON key (scalars return their text;
     *  list/map fields return the JSON form verbatim). */
    private fun DocumentMetadata.jsonField(key: String): String? {
        val json = try { mapper.writeValueAsString(this) } catch (_: Exception) { return null }
        val tree = try { mapper.readTree(json) } catch (_: Exception) { return null }
        val v = tree.get(key) ?: return null
        return when {
            v.isNull() -> null
            v.isTextual() || v.isNumber() -> v.asText()
            else -> v.toString()
        }
    }
}
