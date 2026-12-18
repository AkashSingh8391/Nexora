package com.haawks.shared.tenant

/**
 * Per-thread holder for the PostgreSQL GUCs that back RLS tenant isolation
 * (HDC-ARCH-002 §15, shared-DB/shared-schema rules 7-9). Framework-agnostic
 * (pure Kotlin, no Spring) so both services share one definition of the GUC
 * names and their reset semantics.
 *
 * The RLS policies key on session GUCs:
 *
 *   app.current_tenant      the acting tenant. Empty ("") means NO tenant
 *                          context, so every tenant-keyed policy matches
 *                          ZERO rows and every tenant write is rejected —
 *                          the whole system fails CLOSED.
 *   app.current_firm        the acting firm within that tenant. Empty means
 *                          firm-scoped policies match ZERO rows.
 *   app.auth_email          pre-tenant user lookup by email (login, 2-step
 *                           sign-in, MFA verify). The users policy honours
 *                           this ONLY while app.current_tenant is empty.
 *   app.auth_user_id        pre-tenant user lookup by id (refresh step 2).
 *                           Same empty-tenant gate.
 *   app.auth_session_hash   pre-tenant session lookup by refresh-token
 *                           hash (refresh flow step 1). Same gate.
 *
 * How the values reach the DB session:
 *   1. [TenantAwareDataSource] applies the CURRENT thread state to every
 *      physical connection on acquisition (session-scoped `set_config`)
 *      and resets it on close, so no tenant context leaks to the next
 *      user of a pooled connection. With the no-pool
 *      `DriverManagerDataSource` each connection is fresh per lease, so
 *      acquisition-time apply is also what carries the GUC into the
 *      transaction.
 *   2. Service-layer rebinds (identity login: the tenant is only learned
 *      AFTER the email lookup) call [bindTenant] / [bindAuth*] on this
 *      thread; the next connection acquisition picks the new state up.
 *
 * Callers must only ever bind application-verified material (a verified
 * JWT claim, a validated entity, the onboarding request body) — never
 * raw, client-controlled header values.
 */
object TenantGucState {

    const val GUC_TENANT = "app.current_tenant"
    const val GUC_FIRM = "app.current_firm"
    const val GUC_AUTH_EMAIL = "app.auth_email"
    const val GUC_AUTH_USER_ID = "app.auth_user_id"
    const val GUC_AUTH_SESSION_HASH = "app.auth_session_hash"

    /** Per-thread lease state. One holder per request-processing thread. */
    private data class Lease(
        var tenant: String = "",
        var firm: String = "",
        var authEmail: String = "",
        var authUserId: String = "",
        var authSessionHash: String = ""
    )

    private val lease = ThreadLocal<Lease>()

    private fun current(): Lease = lease.get() ?: Lease().also { lease.set(it) }

    /**
     * Bind the acting tenant for this thread. Clears the pre-tenant auth
     * hints: once the tenant is known, row visibility comes from the strict
     * tenant policy alone, and the DB policies gate the hints on an EMPTY
     * tenant GUC — clearing here keeps thread state and session state in
     * agreement.
     */
    fun bindTenant(tenantId: String?, firmId: String? = null) {
        val l = current()
        l.tenant = sanitizeUuid(tenantId, "tenant")
        l.firm = sanitizeUuid(firmId, "firm")
        l.authEmail = ""
        l.authUserId = ""
        l.authSessionHash = ""
    }

    /** Pre-tenant user lookup by email (login, MFA verify, 2-step sign-in). */
    fun bindAuthEmail(email: String?) {
        current().authEmail = sanitizeEmail(email)
    }

    /** Pre-tenant user lookup by id (refresh flow, step 2). */
    fun bindAuthUserId(userId: String?) {
        current().authUserId = sanitizeUuid(userId, "user id")
    }

    /** Pre-tenant session lookup by refresh-token hash (refresh flow). */
    fun bindAuthSessionHash(tokenHash: String?) {
        current().authSessionHash = sanitizeHex(tokenHash, "session hash")
    }

    fun tenant(): String = current().tenant
    fun firm(): String = current().firm
    fun authEmail(): String = current().authEmail
    fun authUserId(): String = current().authUserId
    fun authSessionHash(): String = current().authSessionHash

    /**
     * One statement that pushes the current thread's GUC state onto a
     * database session, session-scoped. Session scope (isLocal=false) is
     * REQUIRED at connection acquisition: Spring obtains the connection
     * before the transaction opens, and a `SET LOCAL` outside an open
     * transaction is discarded the instant that implicit statement
     * commits — which would leave the GUC empty and fail every query
     * closed.
     */
    fun sessionSetConfigSql(): String =
        setConfigSql(current(), isLocal = false)

    /** Reset every GUC to the empty (fail-closed) state — run on close. */
    fun resetSql(): String =
        setConfigSql(Lease(), isLocal = false)

    private fun setConfigSql(l: Lease, isLocal: Boolean): String =
        "SELECT set_config('$GUC_TENANT', '${l.tenant}', $isLocal), " +
            "set_config('$GUC_FIRM', '${l.firm}', $isLocal), " +
            "set_config('$GUC_AUTH_EMAIL', '${l.authEmail}', $isLocal), " +
            "set_config('$GUC_AUTH_USER_ID', '${l.authUserId}', $isLocal), " +
            "set_config('$GUC_AUTH_SESSION_HASH', '${l.authSessionHash}', $isLocal)"

    /** End of request: remove the thread-local state entirely. */
    fun clear() {
        lease.remove()
    }

    // ── Value sanitisation ─────────────────────────────────────────────────
    // GUC values flow into session state on a shared database; the strict
    // character sets below are what make the (quoted) interpolation in
    // [setConfigSql] safe. UUIDs/hashes are lower-cased because Postgres
    // stores them in lowercase and the policies compare `col::text = GUC`
    // — an upper-case GUC would simply match nothing (fail closed, but the
    // legit own-tenant flow would break). Email case is preserved: the
    // application looks users up by the exact string it stored.

    private fun sanitizeUuid(value: String?, what: String): String {
        if (value.isNullOrBlank()) return ""
        require(
            value.matches(Regex("[0-9a-fA-F-]{1,37}")) &&
                !value.contains('\'') && !value.contains('\\')
        ) { "Unsafe $what value for tenant GUC binding: '$value'" }
        return value.lowercase()
    }

    private fun sanitizeHex(value: String?, what: String): String {
        if (value.isNullOrBlank()) return ""
        require(
            value.matches(Regex("[0-9a-fA-F]{32,64}")) &&
                !value.contains('\'') && !value.contains('\\')
        ) { "Unsafe $what value for tenant GUC binding: '$value'" }
        return value.lowercase()
    }

    private fun sanitizeEmail(value: String?): String {
        if (value.isNullOrBlank()) return ""
        require(
            value.length <= 254 &&
                value.matches(Regex("[a-zA-Z0-9._%+\\-]+@[a-zA-Z0-9.\\-]+"))
        ) { "Unsafe email value for tenant GUC binding: '$value'" }
        return value
    }
}
