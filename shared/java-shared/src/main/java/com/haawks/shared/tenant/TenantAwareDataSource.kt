package com.haawks.shared.tenant

import java.sql.Connection
import java.sql.SQLException
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * DataSource decorator that pushes the per-thread tenant GUC state
 * ([TenantGucState]) onto the PostgreSQL session, with a guaranteed reset.
 *
 * Why apply on acquisition AND reset on close:
 *
 *  - A physical connection is acquired by Spring OUTSIDE the business
 *    transaction (a `DriverManagerDataSource` hands out a fresh connection
 *    per lease with autocommit still on). A `SET LOCAL` issued at that
 *    moment is scoped to the implicit one-statement transaction and dies
 *    before the first business query — so the GUC would silently never
 *    reach RLS and every tenant query would fail closed. Session-scoped
 *    `set_config(..., false)` applied at acquisition survives to the
 *    queries, and is safe on the no-pool setup (the connection dies with
 *    its lease) and on a future pool (reset on close below prevents any
 *    tenant context from leaking to the next user of a pooled connection).
 *  - Mid-request rebinds (e.g. identity login: the tenant is only known
 *    AFTER the email lookup) are pushed to the active transaction's
 *    connection by the service-side binder; the next acquisition picks up
 *    the new thread state automatically.
 *
 * Empty tenant state + empty hints is the normal system state: it is
 * pushed explicitly (never skipped), so every lease starts in a clean,
 * fail-closed session. Tolerates backends without these GUCs (H2 in unit
 * tests) — the RLS layer simply does not apply there.
 *
 * Framework-agnostic (pure `javax.sql`) so both services share it.
 */
class TenantAwareDataSource(
    private val delegate: DataSource,
    private val log: Logger? = null
) : DataSource by delegate {

    override fun getConnection(): Connection {
        val conn = delegate.getConnection()
        applyTenantGucs(conn)
        return wrapping(conn)
    }

    override fun getConnection(username: String?, password: String?): Connection {
        val conn = delegate.getConnection(username, password)
        applyTenantGucs(conn)
        return wrapping(conn)
    }

    /**
     * Pool-safety guarantee (audit ISSUE 2): a pooled physical connection is
     * shared between requests, so on `close()` we reset every tenant GUC to
     * the empty fail-closed state. This is belt-and-braces — acquisition-time
     * apply already overwrites any stale GUCs before a query runs — but with
     * a pool the two together make a cross-request tenant leak structurally
     * impossible: even if the apply on the *next* acquisition were somehow
     * skipped, the previous request's GUCs are already gone.
     *
     * Only the physical connection returned by the delegate is wrapped
     * (never a double-wrap).
     */
    private fun wrapping(conn: Connection): Connection =
        if (conn is TenantConnection) conn else
        object : TenantConnection, java.sql.Connection by conn {
            override fun close() {
                resetTenantGucs(conn)
                conn.close()
            }
        }

    /** Marker so a connection already wrapped here is never wrapped twice. */
    interface TenantConnection

    private fun applyTenantGucs(conn: Connection) {
        try {
            conn.createStatement().use { it.execute(TenantGucState.sessionSetConfigSql()) }
        } catch (e: SQLException) {
            log?.info("TenantAwareDataSource: tenant GUCs not applied (${e.message})")
        }
    }

    /**
     * Reset the session GUCs before the underlying connection is closed so
     * a pooled connection never hands a stale tenant to its next user.
     * (For `DriverManagerDataSource` the physical connection dies with the
     * lease, so this is belt-and-braces; for a pool it is the guarantee.)
     */
    fun resetTenantGucs(conn: Connection) {
        try {
            conn.createStatement().use { it.execute(TenantGucState.resetSql()) }
        } catch (e: SQLException) {
            log?.info("TenantAwareDataSource: GUC reset failed (${e.message})")
        }
    }
}
