package com.haawks.connector.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.connector.bulk.BulkImportStore
import com.haawks.connector.handoff.CaptureHandoff
import com.haawks.connector.store.ConnectionStore
import com.haawks.connector.audit.ConnectorAuditRecorder
import com.haawks.shared.tenant.TenantAwareDataSource
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import javax.sql.DataSource

/**
 * Same pattern as core-app / capture-service / identity: a HikariCP pool
 * wrapped in [TenantAwareDataSource]. The wrapper pushes the acting
 * tenant's GUCs onto the physical connection at acquisition (and resets
 * on close), which activates the PostgreSQL RLS policies on
 * `bulk_imports` / `bulk_import_items` (V2) — a pooled connection can
 * never hand a stale tenant to the next item.
 *
 * The `test` profile swaps in in-memory H2: the GUC/RLS layer simply does
 * not apply there, and the store's WHERE-clause scoping (plus the
 * tenant-isolation tests) is what gets exercised.
 */
@Configuration
class DataSourcesConfig(
    private val wasabiProps: WasabiProperties,
    private val connectorProps: ConnectorProperties
) {

    @Bean
    @Primary
    @Profile("!test")
    fun dataSource(): DataSource {
        // Defaults match the documented local Docker setup (postgres on
        // host port 5433, runtime role haawks_app). Never default to 5432.
        val url = System.getenv("DB_URL") ?: "jdbc:postgresql://localhost:5433/haawks"
        val user = System.getenv("DB_USER") ?: "haawks_app"
        val pass = System.getenv("DB_PASS") ?: "haawks_app"

        val cfg = com.zaxxer.hikari.HikariConfig().apply {
            jdbcUrl = url
            this.username = user
            this.password = pass
            driverClassName = "org.postgresql.Driver"
            maximumPoolSize = 5
            minimumIdle = 1
            connectionTimeout = 10_000L
            keepaliveTime = 60_000L
            maxLifetime = 1_740_000L
            validationTimeout = 3_000L
        }
        val delegate = com.zaxxer.hikari.HikariDataSource(cfg)
        return TenantAwareDataSource(delegate)
    }

    /** Test profile: in-memory H2 (schema seeded by the test resources).
     *  MODE=PostgreSQL gives NOW() + UUID binds matching the portable SQL
     *  the stores use against both backends. */
    @Bean
    @Primary
    @Profile("test")
    fun testDataSource(): DataSource {
        val cfg = com.zaxxer.hikari.HikariConfig().apply {
            jdbcUrl = "jdbc:h2:mem:connector_service_test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
            username = "sa"
            this.password = ""
            driverClassName = "org.h2.Driver"
            maximumPoolSize = 4
            minimumIdle = 1
        }
        return com.zaxxer.hikari.HikariDataSource(cfg)
    }

    /** Named-parameter template bound to the effective DataSource. */
    @Bean
    fun namedJdbcTemplate(dataSource: DataSource): NamedParameterJdbcTemplate =
        NamedParameterJdbcTemplate(dataSource)

    /** The transaction template — the durable capture handoff's
     *  files + document_captures + outbox commit is one transaction. */
    @Bean
    fun txTemplate(txManager: PlatformTransactionManager): TransactionTemplate =
        TransactionTemplate(txManager)

    /** The credential-envelope key (the deployment secret; absent →
     *  sealing disabled + connect refuses to store plaintext). */
    @Bean
    fun credentialKey(): javax.crypto.spec.SecretKeySpec? =
        com.haawks.connector.cred.CredentialEnvelope.keyFrom(System.getenv("CONNECTOR_CREDENTIAL_KEY"))

    /** The connection-registry store (V1 `public.connector_connections`). */
    @Bean
    fun connectionStore(jdbc: NamedParameterJdbcTemplate, key: javax.crypto.spec.SecretKeySpec?, oauth: com.haawks.connector.saas.ProviderOAuth) =
        ConnectionStore(jdbc, key, oauth)

    /** The bulk-import work queue + drain claim (V2/V3). */
    @Bean
    fun bulkImportStore(jdbc: NamedParameterJdbcTemplate): BulkImportStore =
        BulkImportStore(jdbc)

    /** The durable capture handoff (files + document_captures + outbox). */
    @Bean
    fun captureHandoff(jdbc: NamedParameterJdbcTemplate): CaptureHandoff =
        CaptureHandoff(jdbc)

    // ConnectorRegistry (@Component) and ConnectorService (@Service) are
    // component-scanned with constructor injection — no explicit @Bean here
    // (declaring both would collide at startup under Boot 4's
    // no-overriding rule).

    /** The tamper-evident audit recorder (shared audit chain). */
    @Bean
    fun connectorAuditRecorder(jdbc: NamedParameterJdbcTemplate, mapper: ObjectMapper) =
        ConnectorAuditRecorder(jdbc, mapper)

    /**
     * D-009 hardening: after migrate, assert the pipeline schema is
     * ACTUALLY complete. `baseline-on-migrate: true` can silently baseline
     * a pre-migrated schema at v1 and skip the DDL — a green "up to v1
     * baseline" must not boot a service on an incomplete schema.
     */
    @Bean
    @Profile("!test")
    fun flywayMigrationStrategy(dataSource: DataSource): FlywayMigrationStrategy =
        FlywayMigrationStrategy { flyway ->
            flyway.repair()
            flyway.migrate()
            verifyPipelineTables(dataSource)
        }

    private fun verifyPipelineTables(dataSource: DataSource) {
        val required = listOf(
            "bulk_imports", "bulk_import_items"
        )
        val present = LinkedHashSet<String>()
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'tenant_common'"
            ).use { st ->
                st.executeQuery().use { rs ->
                    while (rs.next()) present.add(rs.getString(1).lowercase())
                }
            }
        }
        val missing = required.filter { it !in present }
        require(missing.isEmpty()) {
            "connector-service pipeline schema incomplete after Flyway migrate: missing " +
                missing + " in tenant_common — a baseline strategy likely skipped the " +
                "migration that owns it (V1-skip hazard). Repair before starting the service."
        }
    }
}
