plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // SMTP delivery for the invitation outbox (haawks.email.* — see
    // EmailProperties). The app boots with the provider disabled; no SMTP
    // credentials are required in local development.
    implementation("org.springframework.boot:spring-boot-starter-mail")
    // Sprint 4 (D-001): the DOCUMENT_CAPTURED event producer. Boot 4 split
    // Kafka autoconfigure into its own module (same as spring-boot-flyway) —
    // WITHOUT it the producer bean is not wired the way capture-service's
    // consumer is. Bootstrap server comes from the pre-existing spring.kafka
    // block in application.yml (KAFKA_BROKERS env, default localhost:9092).
    implementation("org.springframework.kafka:spring-kafka")
    implementation("org.springframework.boot:spring-boot-kafka")
    // springdoc 3.x is the Spring Boot 4 line (§15: OpenAPI docs stay pinned in code)
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    // Spring Boot 4's MVC web layer binds @RequestBody with a Jackson 3
    // (tools.jackson) mapper, not the Jackson 2 ObjectMapper bean below.
    // The jackson3 Kotlin module keeps all-default Kotlin data classes
    // deserializable — without it, patch-style request bodies (UpdateFolderRequest
    // rename/move, MoveDocumentRequest, UpdateClientRequest, ...) fail with
    // 400 "Malformed request body" (no-arg ctor + `val` fields, no setters).
    implementation("tools.jackson.module:jackson-module-kotlin")
    // Spring Boot 4's web layer binds @RequestBody with a Jackson 3
    // (tools.jackson) mapper — the Jackson 2 jackson-module-kotlin above only
    // customizes the app-level ObjectMapper bean. Without the Jackson 3 Kotlin
    // module, Kotlin data classes whose constructor params ALL have defaults
    // (e.g. UpdateFolderRequest — rename/move patches) fail to deserialize:
    // Kotlin generates a no-arg constructor, Jackson falls back to no-arg +
    // setter binding, and `val` properties have no setters → 400 "Malformed
    // request body". Required-arg DTOs (CreateFolderRequest) are unaffected,
    // which is why folder CREATE worked while folder RENAME 400'd.
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("com.auth0:java-jwt:4.4.0")
    implementation("org.mindrot:jbcrypt:0.4")
    // AWS SDK v2 (P2 object storage — S3 retrieval noted in ClientFileService).
    // The BOM manages every SDK module version; artifacts stay version-less.
    implementation(platform("software.amazon.awssdk:bom:2.31.74"))
    implementation("software.amazon.awssdk:s3")
    // Boot 4 split the Flyway autoconfigure into its own module; it pulls the
    // Boot-managed flyway-core (12.4.0), which predates PostgreSQL 18 support.
    // §15 pins PG 18 for P1, so pin the first Flyway line with PG 18 support.
    // (Recorded as a managed-version override; re-check when Boot's managed
    //  Flyway supports PG 18+ natively.)
    implementation("org.springframework.boot:spring-boot-flyway")
    // Flyway 13 modularized database support: postgres is a separate artifact.
    implementation("org.flywaydb:flyway-core:13.12.2")
    implementation("org.flywaydb:flyway-database-postgresql:13.12.2")
    implementation("org.postgresql:postgresql")

    implementation(project(":shared:java-shared"))

    // P0-1: the DOCUMENT_CAPTURED producer. core-app owns the capture-time
    // outbox row (same tenant_common.outbox_events table as email) and the
    // OutboxDispatcher routes `document.captured` to Kafka. Boot 4 split
    // the Kafka autoconfigure into its own module, so BOTH artifacts are
    // required (mirrors capture-service): spring-kafka provides
    // KafkaTemplate + @KafkaListener; spring-boot-kafka provides the
    // auto-configuration that registers them against spring.kafka.*.
    implementation("org.springframework.kafka:spring-kafka")
    implementation("org.springframework.boot:spring-boot-kafka")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.mockk:mockk:1.14.12")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    // Embedded-broker tests (the outbox → real Kafka wire proof).
    testImplementation("org.springframework.kafka:spring-kafka-test")
}

// JDK 25 target comes from the root jvmToolchain(25) — no kotlinOptions DSL here
// (kotlinOptions is a hard error in Kotlin 2.3 / Gradle 9).

tasks.withType<Test> {
    useJUnitPlatform()
}
