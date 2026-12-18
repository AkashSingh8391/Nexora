package com.haawks.capture.config

// Boot 4 split the Flyway autoconfigure into its own module; the strategy
// interface moved to org.springframework.boot.flyway.autoconfigure.
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.capture.review.ReviewAuditRecorder
import com.haawks.capture.review.ReviewAuthorization
import com.haawks.capture.store.DocumentClassificationStore
import com.haawks.capture.store.DocumentConfidenceStore
import com.haawks.capture.store.DocumentMetadataStore
import com.haawks.capture.store.DocumentReviewQueueStore
import com.haawks.capture.store.ProcessingJobStore
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import javax.sql.DataSource


/**
 * Same pattern as core-app/identity: a HikariCP pool wrapped in
 * [com.haawks.shared.tenant.TenantAwareDataSource]. The wrapper pushes the
 * acting tenant's GUCs onto the physical connection at acquisition (and
 * resets on close), which is what activates the PostgreSQL RLS policies on
 * `document_processing_jobs` — a pooled connection can never hand a stale
 * tenant to the next job.
 *
 * The `test` profile swaps in an in-memory H2 instead: the GUC/RLS layer
 * simply does not apply there, and the store's WHERE-clause scoping (plus
 * the tenant-isolation tests) is what gets exercised.
 */
@Configuration
class DataSourcesConfig {

    @Bean
    @Primary
    @Profile("!test")
    fun dataSource(): DataSource {
        // Defaults match the documented local Docker setup (postgres:15 on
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
        return com.haawks.shared.tenant.TenantAwareDataSource(delegate)
    }

    /** Test profile: in-memory H2 (schema seeded by the test resources).
     *  MODE=PostgreSQL gives `ON CONFLICT … DO NOTHING` + NOW() semantics
     *  matching the portable SQL the store uses against both backends. */
    @Bean
    @Primary
    @Profile("test")
    fun testDataSource(): DataSource {
        val cfg = com.zaxxer.hikari.HikariConfig().apply {
            jdbcUrl = "jdbc:h2:mem:capture_service_test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
            username = "sa"
            this.password = ""
            driverClassName = "org.h2.Driver"
            maximumPoolSize = 4
            minimumIdle = 1
        }
        return com.zaxxer.hikari.HikariDataSource(cfg)
    }

    /** Named-parameter template bound to the effective DataSource
     *  (the tenant-aware pool in production/dev, H2 in the test profile). */
    @Bean
    fun namedJdbcTemplate(dataSource: DataSource): NamedParameterJdbcTemplate =
        NamedParameterJdbcTemplate(dataSource)

    /** The jobs store (a plain class — registered explicitly, not scanned). */
    @Bean
    fun processingJobStore(jdbc: NamedParameterJdbcTemplate): ProcessingJobStore =
        ProcessingJobStore(jdbc)

    /** The OCR extraction-result store (V4 `extraction_results`). */
    @Bean
    fun extractionResultStore(jdbc: NamedParameterJdbcTemplate) =
        com.haawks.capture.store.ExtractionResultStore(jdbc)

    /** The OCR CLI client (spawns the Python extractor per job). */
    @Bean
    fun ocrClient(ocrProps: com.haawks.capture.config.OcrProperties) =
        com.haawks.capture.ocr.OcrClient(ocrProps)

    /** The metadata-extraction store (one row per document, latest-wins). */
    @Bean
    fun documentMetadataStore(jdbc: NamedParameterJdbcTemplate): DocumentMetadataStore =
        DocumentMetadataStore(jdbc)

    /** The classification + matching result store (one row per document, §7). */
    @Bean
    fun documentClassificationStore(jdbc: NamedParameterJdbcTemplate): com.haawks.capture.store.DocumentClassificationStore =
        com.haawks.capture.store.DocumentClassificationStore(jdbc)

    /** The confidence-evaluation result store (one row per document, latest-wins). */
    @Bean
    fun documentConfidenceStore(jdbc: NamedParameterJdbcTemplate): DocumentConfidenceStore =
        DocumentConfidenceStore(jdbc)

    /** The review-queue store (one open item per document; guarded transitions). */
    @Bean
    fun documentReviewQueueStore(jdbc: NamedParameterJdbcTemplate): DocumentReviewQueueStore =
        DocumentReviewQueueStore(jdbc)

    /** Reviewer capability validation (users × roles, tenant+firm scoped). */
    @Bean
    fun reviewAuthorization(jdbc: NamedParameterJdbcTemplate, objectMapper: ObjectMapper): ReviewAuthorization =
        ReviewAuthorization(jdbc, objectMapper)

    /** Seals review decisions into the shared tamper-evident audit chain. */
    @Bean
    fun reviewAuditRecorder(jdbc: NamedParameterJdbcTemplate, objectMapper: ObjectMapper): ReviewAuditRecorder =
        ReviewAuditRecorder(jdbc, objectMapper)

    /**
     * The review-queue original-document preview store (Phase 5 §5-A):
     * read-only `files` row + the existing [DocumentStorage] (size-capped)
     * for the inline preview bytes. FIRM-SCOPED, no core-app grant matrix.
     */
    @Bean
    fun documentPreviewStore(
        jdbc: NamedParameterJdbcTemplate,
        storage: com.haawks.capture.storage.DocumentStorage
    ) = com.haawks.capture.store.DocumentPreviewStore(jdbc, storage)

    /** The Review Queue operations (§5 + Phase 5 read surface). */
    @Bean
    fun reviewQueueService(
        queue: DocumentReviewQueueStore,
        confidence: DocumentConfidenceStore,
        clients: com.haawks.capture.matching.ClientRecordRepository,
        auth: ReviewAuthorization,
        audit: ReviewAuditRecorder,
        objectMapper: ObjectMapper,
        filing: com.haawks.capture.filing.FilingService,
        filingProps: com.haawks.capture.filing.FilingProperties,
        classification: com.haawks.capture.store.DocumentClassificationStore,
        metadata: DocumentMetadataStore,
        extraction: com.haawks.capture.store.ExtractionResultStore,
        preview: com.haawks.capture.store.DocumentPreviewStore
    ): com.haawks.capture.review.ReviewQueueService =
        com.haawks.capture.review.ReviewQueueService(
            queue, confidence, clients, auth, audit, objectMapper, filing, filingProps,
            classification, metadata, extraction, preview
        )

    /** Staff metadata-correction log (V6 `document_corrections`) — append-only. */
    @Bean
    fun correctionStore(jdbc: NamedParameterJdbcTemplate) =
        com.haawks.capture.correction.CorrectionStore(jdbc)

    /** The staff-correction operations (§2) — versioned, never overwrites the
     *  extractor; write-capability gated (D-010: `auth.canDecide`). */
    @Bean
    fun correctionService(
        corrections: com.haawks.capture.correction.CorrectionStore,
        metadata: DocumentMetadataStore,
        audit: ReviewAuditRecorder,
        objectMapper: ObjectMapper,
        auth: ReviewAuthorization
    ) = com.haawks.capture.correction.CorrectionService(corrections, metadata, audit, objectMapper, auth)

    /** The filing placement-record store (V6 `document_filing`). */
    @Bean
    fun filingStore(jdbc: NamedParameterJdbcTemplate) =
        com.haawks.capture.filing.FilingStore(jdbc)

    /** Read / find-or-create access to core-app's Client-File + folder tables (V1/V22/V8). */
    @Bean
    fun filingContextStore(jdbc: NamedParameterJdbcTemplate) =
        com.haawks.capture.filing.FilingContextStore(jdbc)

    /**
     * Sprint 6 (F3) — the staff document search + capture-log feed: a READ-ONLY
     * projection over the existing tenant_common tables (files /
     * document_captures / document_classification / clients), fronted with the
     * same two-tier capability + grant gates as the filing stage.
     */
    @Bean
    fun documentSearchStore(jdbc: NamedParameterJdbcTemplate) =
        com.haawks.capture.search.DocumentSearchStore(jdbc)

    @Bean
    fun documentSearchService(
        store: com.haawks.capture.search.DocumentSearchStore,
        auth: ReviewAuthorization,
    ) = com.haawks.capture.search.DocumentSearchService(store, auth)

    /** Automatic + staff-assisted Filing (§4 / §12 / §13) — reuse, not duplication. */
    @Bean
    fun filingService(
        queue: DocumentReviewQueueStore,
        filing: com.haawks.capture.filing.FilingStore,
        context: com.haawks.capture.filing.FilingContextStore,
        corrections: com.haawks.capture.correction.CorrectionService,
        classification: DocumentClassificationStore,
        confidence: DocumentConfidenceStore,
        metadata: DocumentMetadataStore,
        props: com.haawks.capture.filing.FilingProperties,
        audit: ReviewAuditRecorder,
        auth: ReviewAuthorization,
        objectMapper: ObjectMapper
    ) = com.haawks.capture.filing.FilingService(
        queue, filing, context, corrections, classification, confidence, metadata, props, audit, auth, objectMapper
    )

    // NOTE: verify against the plain [DataSource], NOT the NamedParameterJdbcTemplate
    // bean — that bean's own init runs the Flyway initializer (this strategy),
    // so depending on it here is a circular bean reference that fails boot.
    @Bean
    @Profile("!test")
    fun flywayMigrationStrategy(
        dataSource: DataSource
    ): FlywayMigrationStrategy =
        FlywayMigrationStrategy { flyway ->
            flyway.repair()
            flyway.migrate()
            // D-009 hardening: after migrate, assert the pipeline schema is
            // ACTUALLY complete. `baseline-on-migrate: true` can silently
            // baseline a pre-migrated schema at v1 and skip V1's DDL — a
            // green "Migrating schema … up to v1 baseline" must not boot a
            // service on an incomplete schema.
            verifyPipelineTables(dataSource)
        }

    /**
     * D-009: the post-migration table-presence check. All 8 capture pipeline
     * tables (V1–V6) must exist in `tenant_common` after a migrate; a
     * missing table means the baseline strategy skipped the migration that
     * owns it (the V1-skip hazard), so boot fails LOUD with the exact
     * missing list instead of the first pipeline write failing with
     * `relation "tenant_common.document_…" does not exist` hours later.
     */
    private fun verifyPipelineTables(dataSource: DataSource) {
        val required = listOf(
            "document_processing_jobs", "document_metadata", "document_classification",
            "extraction_results", "document_confidence", "document_review_queue",
            "document_corrections", "document_filing",
            "document_processing_job_attempts"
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
            "capture-service pipeline schema incomplete after Flyway migrate: missing " +
                missing + " in tenant_common — a baseline strategy likely skipped the " +
                "migration that owns it (D-009, baseline-on-migrate V1-skip). Repair per " +
                "W4_FLYWAY_MIGRATION_REPORT.md §5 before starting the service."
        }
    }
}
