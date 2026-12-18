package com.haawks.capture.store

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.support.TestData
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.sql.DriverManager
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * T5-02 / D-008 — the native-Postgres type-bind smoke test that would have
 * caught the D-011/D-012/D-013 class (UUID / Instant / JSONB binds that the
 * H2 mirror silently accepts and native PostgreSQL rejects).
 *
 * **Opt-in by design:** a plain `./gradlew test` run has no Postgres DSN, so
 * the test's JUnit assumption is not met and it is **skipped** (never a
 * failure). To run it against a real PostgreSQL instance:
 *
 *   SMOKE_PG_URL="jdbc:postgresql://host:5432/haawks" \
 *   SMOKE_PG_USER=... SMOKE_PG_PASS=... \
 *   ./gradlew :services:capture-service:test \
 *       --tests "com.haawks.capture.store.PostgresTypeBindSmokeTest"
 *
 * What it proves (in ONE session, zero schema/data mutation):
 *  - the connection really is native PostgreSQL (the H2-in-PostgreSQL-mode
 *    mirror is exactly what masks this whole class);
 *  - `java.util.UUID` binds into UUID columns (D-011 convention, via
 *    [UuidBinds]);
 *  - `java.sql.Timestamp.from(Instant.now())` binds into TIMESTAMP columns
 *    (D-012 convention) — and a raw `java.time.Instant` bind FAILS on
 *    native Postgres, so the test discriminates backends;
 *  - JSON strings bound as `Types.OTHER` round-trip into JSONB columns as
 *    CLEAN parseable JSON (D-013 convention — an escaped double-JSON string
 *    would mean this ran on the H2 mirror, the masking path);
 *  - `Types.NULL` guards round-trip for nullable JSON.
 *
 * The scratch table is `TEMP` (session-scoped, auto-dropped on connection
 * close) — no persistent DDL, no application data touched (rule 15).
 */
class PostgresTypeBindSmokeTest {

    @Test
    fun `uuid + timestamp + jsonb round-trip use the production bind conventions`() {
        val url = System.getenv("SMOKE_PG_URL")
        assumeTrue(url != null, "opt-in smoke test — set SMOKE_PG_URL/SMOKE_PG_USER/SMOKE_PG_PASS to run against native PostgreSQL")
        val user = System.getenv("SMOKE_PG_USER") ?: ""
        val pass = System.getenv("SMOKE_PG_PASS") ?: ""

        DriverManager.getConnection(url, user, pass).use { conn ->
            // Guard 1: native Postgres or the test is worthless (the H2
            // mirror is the very thing that masks D-011..D-013).
            assertEquals("PostgreSQL", conn.metaData.databaseProductName,
                "the smoke test must run against NATIVE PostgreSQL — an H2 mirror re-masks the whole class")

            conn.createStatement().use {
                it.executeUpdate(
                    """CREATE TEMP TABLE w4_typebind_smoke (
                            id            UUID PRIMARY KEY,
                            tenant_id     UUID NOT NULL,
                            created_at    TIMESTAMP NOT NULL,
                            nullable_at   TIMESTAMP,
                            payload       JSONB,
                            nullable_payload JSONB
                        )"""
                )
            }

            // D-011: ids as java.util.UUID objects (UuidBinds convention).
            val id = UUID.randomUUID()
            // D-012: write a microsecond-truncated timestamp so the Postgres
            // round-trip is EXACT (TIMESTAMP is microsecond-precision; a
            // nanosecond-precision Instant.now() would differ sub-µs on read).
            val now = Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MICROS))
            // D-013: JSONB bound as Types.OTHER (the portable convention —
            // `::jsonb` casts are NOT portable; H2 readback poisons them).
            val payload = """{"companyName":"ABC","values":[1,2,3],"nested":{"a":true}}"""

            conn.prepareStatement("INSERT INTO w4_typebind_smoke VALUES (?,?,?,?,?,?)").use { ps ->
                ps.setObject(1, id)
                ps.setObject(2, UuidBinds.bind(TestData.TENANT))
                // D-012: java.sql.Timestamp.from(Instant) — the fixed convention.
                ps.setObject(3, now)
                ps.setNull(4, Types.NULL)
                ps.setObject(5, payload, Types.OTHER)
                ps.setNull(6, Types.NULL)
                assertEquals(1, ps.executeUpdate())
            }

            conn.prepareStatement("SELECT * FROM w4_typebind_smoke").use { st ->
                st.executeQuery().use { rs ->
                    assertTrue(rs.next(), "the smoke row must exist")
                    assertEquals(id, rs.getObject(1, UUID::class.java), "UUID round-trips")
                    assertEquals(UUID.fromString(TestData.TENANT), rs.getObject(2, UUID::class.java), "UuidBinds.bind round-trips")
                    assertEquals(now.toInstant(), rs.getTimestamp(3).toInstant(), "Timestamp round-trips")
                    assertNull(rs.getObject(4), "Types.NULL round-trips")
                    val readBack = rs.getString(5)
                    val node = ObjectMapper().readTree(readBack)
                    assertEquals("ABC", node.get("companyName").asText(),
                        "JSONB must read back as CLEAN parseable JSON — a wrapped/escaped string is the H2-masking signature")
                    assertEquals(3, node.get("values").size())
                    assertNull(rs.getString(6), "nullable JSONB bound Types.NULL stays null")
                }
            }

            // Guard 2 (the backend discriminator): the PRE-FIX convention —
            // a raw java.time.Instant with no SQL type hint — must FAIL on
            // native Postgres (that failure is D-012 itself). If it passes,
            // this connection is not enforcing native types and the test has
            // proven nothing.
            var instantBindFailed = false
            try {
                conn.prepareStatement("INSERT INTO w4_typebind_smoke (id, tenant_id, created_at, nullable_at, payload, nullable_payload) VALUES (?,?,?,?,?,?)").use { ps ->
                    ps.setObject(1, UUID.randomUUID())
                    ps.setObject(2, UuidBinds.bind(TestData.TENANT))
                    ps.setObject(3, Instant.now())
                    ps.setNull(4, Types.NULL)
                    ps.setObject(5, payload, Types.OTHER)
                    ps.setNull(6, Types.NULL)
                    ps.executeUpdate()
                }
            } catch (_: Exception) {
                instantBindFailed = true
            }
            assertTrue(
                instantBindFailed,
                "a raw java.time.Instant bind unexpectedly succeeded — this connection is not " +
                    "enforcing native Postgres types, so the D-012 negative case proves nothing"
            )
        }
    }
}
