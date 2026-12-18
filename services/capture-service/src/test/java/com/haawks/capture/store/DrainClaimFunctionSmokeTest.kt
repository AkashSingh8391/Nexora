package com.haawks.capture.store

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.sql.DriverManager
import java.util.UUID

/**
 * D-017 — the native-Postgres proof that the V7 `SECURITY DEFINER`
 * `tenant_common.claim_stale_capture_jobs` function actually reclaims a
 * stuck QUEUED row cross-tenant. This is the one part of the drain runner
 * the H2 test profile cannot exercise (no PL/pgSQL, no RLS) — the H2 path
 * runs the portable fallback, which proves the RULE but not the FUNCTION.
 *
 * **Opt-in by design:** a plain `./gradlew test` has no Postgres DSN, so the
 * JUnit assumption is unmet and the test is **skipped** (never a failure).
 * To run it against a real PostgreSQL instance:
 *
 *   SMOKE_PG_URL="jdbc:postgresql://host:5432/haawks" \
 *   SMOKE_PG_USER=... SMOKE_PG_PASS=... \
 *   ./gradlew :services:capture-service:test \
 *       --tests "com.haawks.capture.store.DrainClaimFunctionSmokeTest"
 *
 * Scratch-safety: every row this test touches is owned by a FRESH random
 * tenant/firm/document UUID it generated this run, so it can never collide
 * with — or delete — real data (rule 15). The scratch row is always
 * cleaned up in a `finally`. The tenant + firm GUCs are set to the
 * scratch tenant/firm so the RLS policy admits the insert/delete no matter
 * which role the DSN connects as; the claim itself runs as the function owner
 * (BYPASSRLS), which is exactly the cross-tenant behaviour under test.
 */
class DrainClaimFunctionSmokeTest {

    @Test
    fun `the V7 claim function reclaims a stuck QUEUED row cross-tenant`() {
        val url = System.getenv("SMOKE_PG_URL")
        assumeTrue(url != null, "opt-in D-017 drain-claim smoke — set SMOKE_PG_URL/SMOKE_PG_USER/SMOKE_PG_PASS to run against native PostgreSQL")
        val user = System.getenv("SMOKE_PG_USER") ?: ""
        val pass = System.getenv("SMOKE_PG_PASS") ?: ""

        val scratchId = UUID.randomUUID().toString()
        val scratchTenant = UUID.randomUUID().toString()
        val scratchFirm = UUID.randomUUID().toString()
        val scratchDoc = UUID.randomUUID().toString()
        val scratchEvent = "w4-drain-smoke-$scratchTenant"

        DriverManager.getConnection(url, user, pass).use { conn ->
            // Admit the scratch row under RLS: the policy keys on the GUC.
            conn.createStatement().use {
                // `SELECT set_config(...)` RETURNS a row — `executeUpdate`
                // rejects it on native PostgreSQL ("A result was returned
                // when none was expected"); a plain `execute` is correct
                // for statements that may or may not yield a result.
                it.execute(
                    "SELECT set_config('app.current_tenant', '$scratchTenant', false), " +
                        "set_config('app.current_firm', '$scratchFirm', false)"
                )
            }

            // Seed a stuck QUEUED row a crashed worker would have left.
            // `id` has no column default (plain `UUID PRIMARY KEY`), so it
            // must be supplied — H2's test mirror auto-generates it, which is
            // why this only surfaces on native PostgreSQL.
            conn.prepareStatement(
                "INSERT INTO tenant_common.document_processing_jobs " +
                    "(id, event_id, tenant_id, firm_id, document_id, status) " +
                    "VALUES (?, ?, ?, ?, ?, 'QUEUED')"
            ).use { ps ->
                ps.setObject(1, UuidBinds.bind(scratchId))
                ps.setString(2, scratchEvent)
                ps.setObject(3, UuidBinds.bind(scratchTenant))
                ps.setObject(4, UuidBinds.bind(scratchFirm))
                ps.setObject(5, UuidBinds.bind(scratchDoc))
                assertEquals(1, ps.executeUpdate(), "the scratch QUEUED row must insert")
            }

            try {
                // The claim (V7 SECURITY DEFINER function): cross-tenant, no
                // tenant GUC required of the claim itself.
                conn.prepareStatement(
                    "SELECT * FROM tenant_common.claim_stale_capture_jobs(5, 300000)"
                ).use { st ->
                    st.executeQuery().use { rs ->
                        var claimedEvent: String? = null
                        var claimedStatus: String? = null
                        while (rs.next()) {
                            if (rs.getString(1) == scratchEvent) {
                                claimedEvent = rs.getString(1)
                                claimedStatus = rs.getString(8) // `status` is the 8th RETURNING column
                            }
                        }
                        assertEquals(scratchEvent, claimedEvent,
                            "the claim function must return the stuck row")
                        assertEquals("PROCESSING", claimedStatus,
                            "the claim flips QUEUED → PROCESSING (started_at re-stamped)")
                    }
                }

                // Confirm the flip is durable (the row is now PROCESSING).
                conn.prepareStatement(
                    "SELECT status FROM tenant_common.document_processing_jobs WHERE event_id = ?"
                ).use { st ->
                    st.setString(1, scratchEvent)
                    st.executeQuery().use { rs ->
                        assertTrue(rs.next(), "the scratch row must still be present")
                        assertEquals("PROCESSING", rs.getString(1), "claim re-stamped the row to PROCESSING")
                    }
                }
            } finally {
                // Always clean up the scratch row (rule 15: no residue).
                conn.prepareStatement(
                    "DELETE FROM tenant_common.document_processing_jobs WHERE event_id = ?"
                ).use { st ->
                    st.setString(1, scratchEvent)
                    st.executeUpdate()
                }
            }
        }
    }
}
