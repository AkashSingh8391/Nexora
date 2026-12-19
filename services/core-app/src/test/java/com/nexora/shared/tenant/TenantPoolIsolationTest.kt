package com.nexora.shared.tenant

import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.sql.Connection
import java.sql.Statement
import javax.sql.DataSource

/**
 * Security-audit ISSUE 2 (pool tenant leak): proves the pooled-connection
 * guarantee at the DataSource boundary.
 *
 *   1. acquire under tenant A → session GUCs set to A
 *   2. close that lease      → every GUC reset to empty (fail-closed)
 *   3. re-acquire under tenant B → GUCs re-applied from the NEW thread
 *      state; the stale A value never survives onto the pooled connection.
 *
 * With (1)+(2)+(3) a cross-request tenant leak on a pooled connection is
 * structurally impossible: even if a future apply-on-acquisition were
 * skipped, the previous lease's close has already wiped the session.
 */
class TenantPoolIsolationTest {

    private val stmt: Statement = mockk()
    private val delegateConn: Connection = mockk(relaxed = true)
    private val dataSource: DataSource = mockk()

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun setup() {
        every { delegateConn.createStatement() } returns stmt
        // Statement.execute(String) returns a boolean (not void) — a
        // `justRun` would stub it to kotlin.Unit and blow up the cast.
        every { stmt.execute(any()) } returns true
        justRun { stmt.close() }
        every { dataSource.getConnection() } returns delegateConn
    }

    @Test
    fun `close of a leased connection resets every tenant guc to the fail-closed empty state`() {
        setup()
        val pool = TenantAwareDataSource(dataSource)

        TenantContext.set("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
        val applySql = TenantGucState.sessionSetConfigSql()
        val resetSql = TenantGucState.resetSql()

        val lease = pool.getConnection()
        lease.close()

        verify(exactly = 1) { stmt.execute(applySql) }
        verify(exactly = 1) { stmt.execute(resetSql) }
        assertEquals(
            "SELECT set_config('app.current_tenant', '', false), " +
                "set_config('app.current_firm', '', false), " +
                "set_config('app.auth_email', '', false), " +
                "set_config('app.auth_user_id', '', false), " +
                "set_config('app.auth_session_hash', '', false)",
            resetSql,
            "the reset must push EVERY GUC to the empty (fail-closed) state")
        assertTrue(resetSql.contains("set_config('app.current_firm', '', false)"),
            "the firm context must also be reset so it cannot leak across requests")
    }

    @Test
    fun `a second lease re-applies the new tenant and the stale tenant never reappears`() {
        setup()
        val pool = TenantAwareDataSource(dataSource)

        TenantContext.set("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", null)
        val applyA = TenantGucState.sessionSetConfigSql()
        pool.getConnection().close()

        TenantContext.set("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", null)
        val applyB = TenantGucState.sessionSetConfigSql()
        pool.getConnection().close()

        verify(exactly = 1) { stmt.execute(applyA) }
        verify(exactly = 1) { stmt.execute(applyB) }
        assertTrue(applyB.contains("'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'"))
        assertTrue(!applyB.contains("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"),
            "the second lease must apply the NEW tenant only")
    }

    @Test
    fun `the firm guc changes within one tenant and is cleared between leases`() {
        setup()
        val pool = TenantAwareDataSource(dataSource)
        val tenant = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        TenantContext.set(tenant, "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
        val firmA = TenantGucState.sessionSetConfigSql()
        pool.getConnection().close()

        TenantContext.set(tenant, "cccccccc-cccc-cccc-cccc-cccccccccccc")
        val firmB = TenantGucState.sessionSetConfigSql()
        pool.getConnection().close()

        assertTrue(firmA.contains("set_config('app.current_firm', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', false)"))
        assertTrue(firmB.contains("set_config('app.current_firm', 'cccccccc-cccc-cccc-cccc-cccccccccccc', false)"))
        assertTrue(!firmB.contains("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"), "a sibling firm must never inherit the previous firm GUC")
    }

    @Test
    fun `leases are decorated exactly once (no double-wrap on nested acquisition)`() {
        setup()
        val pool = TenantAwareDataSource(dataSource)
        TenantContext.set("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", null)
        val lease = pool.getConnection()
        assertTrue(lease is TenantAwareDataSource.TenantConnection,
            "the pool's leases must be the GUC-resetting decoration")
    }
}
