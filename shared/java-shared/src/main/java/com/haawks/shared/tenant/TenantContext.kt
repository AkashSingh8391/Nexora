package com.haawks.shared.tenant

/**
 * Per-request tenant + pre-tenant auth-hint state, shared by both services.
 *
 * [tenantId]/[firmId] is the acting tenant for the current request thread.
 * [TenantGucState] is the PostgreSQL-side half of the same context: the
 * session GUCs (`app.current_tenant`, the `app.auth_*` hints) that RLS
 * policies key on. They are kept in one object so the filter that
 * establishes the context and the [TenantAwareDataSource] that pushes it
 * onto the connection always agree on the values.
 */
object TenantContext {

    private val tenantHolder = ThreadLocal<String?>()
    private val firmHolder = ThreadLocal<String?>()

    /**
     * Establish the acting tenant for this thread. Callers must pass
     * values resolved from a VERIFIED source (the JWT claims published by
     * the auth filter) — never raw, client-controlled headers.
     */
    fun set(tenantId: String?, firmId: String? = null) {
        tenantHolder.set(tenantId)
        firmHolder.set(firmId)
        TenantGucState.bindTenant(tenantId, firmId)
    }

    fun clear() {
        tenantHolder.remove()
        firmHolder.remove()
        TenantGucState.clear()
    }

    fun tenantId(): String? = tenantHolder.get()
    fun firmId(): String? = firmHolder.get()
}
