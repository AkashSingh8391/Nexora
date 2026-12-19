package com.nexora.capture.search

import com.nexora.capture.review.ReviewAuthorization
import com.nexora.capture.review.UnauthorizedReviewerException
import com.nexora.shared.tenant.TenantContext
import java.time.Instant

/**
 * Sprint 6 (F3 "Search & filters / document discovery / capture-log
 * highlights"): the staff-facing document search + capture feed, fronting
 * [DocumentSearchStore] with the SAME two-tier authorisation the filing
 * stage uses (§9 / §405–406, §407):
 *
 *  1. Role tier — a read capability on client-file records
 *     ([ReviewAuthorization.canRead]: any `client_file:read` / `preview` /
 *     `download` cap or FIRM_ADMIN's `*`). Denied → [UnauthorizedReviewerException]
 *     (403).
 *  2. Object tier — a `*`-role caller (bypass) sees the whole firm;
 *     everyone else is filtered to the client files they hold a live read
 *     grant on ([DocumentSearchStore.objectTierClause], mirroring core-app
 *     `ClientFileGrantService.hasAccess` read semantics: a `write` grant
 *     implies read, revoked / expired grants excluded). No grants →
 *     an EMPTY result set, never a guess and never a 403 (PRD §7.3
 *     "results permission-filtered" — filtering, not denial, is the
 *     object tier).
 *
 * Nothing here writes: the search + feed are pure reads over the existing
 * `tenant_common` tables.
 */
class DocumentSearchService(
    private val store: DocumentSearchStore,
    private val auth: ReviewAuthorization,
) {
    /**
     * The permission-filtered document search. [userId] is the verified
     * JWT subject; the tenant/firm come from the acting [TenantContext]
     * (bound by the caller from the verified token — never client headers).
     */
    fun search(
        tenantId: String,
        firmId: String,
        userId: String,
        q: String? = null,
        clientId: String? = null,
        documentType: String? = null,
        category: String? = null,
        source: String? = null,
        from: Instant? = null,
        to: Instant? = null,
        limit: Int = 50,
    ): List<DocumentSearchStore.Hit> {
        val bypass = requireReadable(tenantId, firmId, userId)
        return withContext(tenantId, firmId) {
            store.search(
                tenantId, firmId, userId, bypass,
                DocumentSearchStore.SearchQuery(
                    q = q, clientId = clientId, documentType = documentType,
                    category = category, source = source, from = from, to = to,
                    limit = limit,
                )
            )
        }
    }

    /** The F3 "capture log highlights" feed — firm-scoped, read-capability gated. */
    fun captureLog(
        tenantId: String,
        firmId: String,
        userId: String,
        limit: Int = 20,
    ): List<DocumentSearchStore.CaptureEntry> {
        val bypass = requireReadable(tenantId, firmId, userId)
        return withContext(tenantId, firmId) { store.captureLog(tenantId, firmId, userId, bypass, limit) }
    }

    /**
     * The role-tier gate; returns the object-tier bypass flag
     * (`true` = the `*`-role caller sees the whole firm, `false` = the
     * caller is filtered to their live read-granted client files). A
     * denial is a plain [UnauthorizedReviewerException] (403): the search
     * is a read projection and does not itself write to the audit chain —
     * the review-queue reads seal their denials, not the search (the two
     * share the same [ReviewAuthorization] gate, §7).
     */
    private fun requireReadable(tenantId: String, firmId: String, userId: String): Boolean {
        if (!withContext(tenantId, firmId) { auth.canRead(userId, firmId) }) {
            throw UnauthorizedReviewerException(userId)
        }
        return withContext(tenantId, firmId) { auth.bypassesObjectGrants(userId, firmId) }
    }

    /** Bind the acting tenant context for the scoped store calls. */
    private inline fun <T> withContext(tenantId: String, firmId: String, block: () -> T): T {
        TenantContext.set(tenantId, firmId)
        return try { block() } finally { TenantContext.clear() }
    }
}
