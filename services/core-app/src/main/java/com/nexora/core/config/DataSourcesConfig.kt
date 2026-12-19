package com.nexora.core.config

// Boot 4 split the Flyway autoconfigure into its own module; the strategy
// interface moved to org.springframework.boot.flyway.autoconfigure.
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import javax.sql.DataSource

@Configuration
class DataSourcesConfig {

    @Bean
    @Primary
    fun dataSource(): DataSource {
        // Defaults match the documented local Docker setup (README quick start):
        // postgres:15 container on host port 5433, runtime role nexora_app
        // (V9 RLS; the migrator role connects separately via FLYWAY_USER).
        // A local Postgres on 5432 is a common trap — never default to it.
        val url = System.getenv("DB_URL") ?: "jdbc:postgresql://localhost:5433/nexora"
        val user = System.getenv("DB_USER") ?: "nexora_app"
        val pass = System.getenv("DB_PASS") ?: "nexora_app"

        // HikariCP (Spring Boot's default JDBC pool). The previous
        // DriverManagerDataSource created a NEW physical connection (TCP +
        // TLS + auth to RDS, ~90 ms) for EVERY database operation and threw
        // it away — so an endpoint running N statements paid N handshakes
        // (~0.7 s floor on every in-app request). Pooled connections are
        // reused: the tenant GUCs are still applied on each ACQUISITION by
        // TenantAwareDataSource (session-scoped set_config overwrites any
        // pooled state), so RLS tenant isolation is unchanged.
        val cfg = com.zaxxer.hikari.HikariConfig().apply {
            jdbcUrl = url
            this.username = user
            this.password = pass
            driverClassName = "org.postgresql.Driver"
            maximumPoolSize = 10      // 512-CPU Fargate task; RDS t4g handles this easily
            minimumIdle = 2           // keep warm so post-idle-wake requests don't cold-connect
            connectionTimeout = 10_000L
            keepaliveTime = 60_000L   // ping idle connections so RDS never reaps them mid-pool
            maxLifetime = 1_740_000L  // recycle before RDS idle-timeout (29 min)
            validationTimeout = 3_000L
        }
        val delegate = com.zaxxer.hikari.HikariDataSource(cfg)
        return com.nexora.shared.tenant.TenantAwareDataSource(delegate)
    }

    @Bean
    fun flywayMigrationStrategy(): FlywayMigrationStrategy =
        FlywayMigrationStrategy { flyway ->
            flyway.repair()
            flyway.migrate()
        }

}
