package com.nexora.identity.service

import com.nexora.shared.tenant.TenantGucState
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.jdbc.datasource.ConnectionHolder
import javax.sql.DataSource

/**
 * Service-level binder for the identity-service's pre-tenant authentication
 * flows (login / 2-step sign-in / MFA / refresh / self-service).
 *
 * The shared [TenantGucState] thread-local is what [com.nexora.shared.tenant.TenantAwareDataSource]
 * pushes onto every physical connection at acquisition time, so binding
 * here is enough: the next repository call opens a fresh connection
 * (`DriverManagerDataSource` — no pool) and picks the new GUC state up.
 *
 * The bindings mirror the RLS policy exceptions in V9:
 *   - [bindAuthEmail]      — pre-tenant user lookup by exact email
 *   - [bindAuthUserId]     — pre-tenant user lookup by id (refresh step 2 / self-service)
 *   - [bindAuthSessionHash]— pre-tenant session lookup by refresh-token hash
 *   - [bindTenant]         — after the tenant is known (from the user row or
 *     the verified JWT claim); strict tenant policies take over, hints are
 *     cleared. Drift between two different non-empty tenants on one
 *     request is a hard error (context confusion would silently re-scope
 *     every subsequent query).
 */
@Component
open class TenantContextBinder(private val dataSource: DataSource) {

    open fun bindTenant(tenantId: String?, firmId: String? = null) {
        val normalized = tenantId?.lowercase() ?: ""
        val previous = TenantGucState.tenant()
        if (previous.isNotEmpty() && normalized.isNotEmpty() && previous != normalized) {
            throw IllegalStateException(
                "Tenant context drift: bound to '$previous' but '$normalized' requested"
            )
        }
        TenantGucState.bindTenant(normalized.ifEmpty { null }, firmId)
        syncTransaction()
    }

    // JPA may already have borrowed the connection before the service binds its context.
    private fun syncTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) return
        val holder = TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder ?: return
        val connection = holder.connection
        if (connection.metaData.databaseProductName != "PostgreSQL") return
        connection.prepareStatement(
            "SELECT set_config('app.current_tenant', ?, true), set_config('app.current_firm', ?, true), " +
                "set_config('app.auth_email', ?, true), set_config('app.auth_user_id', ?, true), " +
                "set_config('app.auth_session_hash', ?, true)"
        ).use { stmt ->
            stmt.setString(1, TenantGucState.tenant())
            stmt.setString(2, TenantGucState.firm())
            stmt.setString(3, TenantGucState.authEmail())
            stmt.setString(4, TenantGucState.authUserId())
            stmt.setString(5, TenantGucState.authSessionHash())
            stmt.execute()
        }
    }

    open fun bindAuthEmail(email: String?) {
        TenantGucState.bindAuthEmail(email)
        syncTransaction()
    }

    open fun bindAuthUserId(userId: String?) {
        TenantGucState.bindAuthUserId(userId?.lowercase())
        syncTransaction()
    }

    open fun bindAuthSessionHash(tokenHash: String?) {
        TenantGucState.bindAuthSessionHash(tokenHash?.lowercase())
        syncTransaction()
    }

    /**
     * Guard: when a transaction is active on the shared DataSource, verify
     * the session GUC actually matches the bound tenant — catches
     * mis-bound connections early instead of failing closed at query time.
     * Outside an active transaction this is a no-op (the state will be
     * applied at the next connection acquisition).
     */
    open fun assertBound() {
        val expected = TenantGucState.tenant()
        if (expected.isEmpty()) return
        val active = (TransactionSynchronizationManager.getResource(dataSource) as? ConnectionHolder)?.connection ?: return
        active.createStatement().use { st ->
            st.executeQuery("SELECT current_setting('app.current_tenant', true)").use { rs ->
                rs.next()
                val current = rs.getString(1)
                if (current != expected) {
                    throw IllegalStateException(
                        "Tenant RLS context mismatch: session '$current' expected '$expected'"
                    )
                }
            }
        }
    }

    open fun clear() = TenantGucState.clear()
}
