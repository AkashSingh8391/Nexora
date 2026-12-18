plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Sprint 4 (D-003): the staff-facing REST facade over the review-queue /
    // correction / filing services. Adds a servlet web layer to this
    // otherwise Kafka-in/worker service; the HTTP surface is small, JWT-gated
    // (same shared secret as core-app/identity-service) and every call still
    // lands in the SAME tenant-+firm-scoped store SQL + RLS as the pipeline.
    implementation("org.springframework.boot:spring-boot-starter-web")
    // Same JWT library + version as core-app/identity-service so one shared
    // HMAC secret verifies all three services' tokens.
    implementation("com.auth0:java-jwt:4.4.0")
    // Kafka consumer for DOCUMENT_CAPTURED events (string payloads; JSON parsed in-app).
    implementation("org.springframework.kafka:spring-kafka")
    // Boot 4 moved the Kafka autoconfigure out of spring-boot-autoconfigure
    // into its own module (same split as spring-boot-flyway / spring-boot-jdbc).
    // WITHOUT it the @KafkaListener BeanPostProcessor is never registered and
    // the consumer silently never starts (produces land, nothing consumes).
    implementation("org.springframework.boot:spring-boot-kafka")
    // JDBC access for the processing-jobs table + document lookups.
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // AWS SDK v2 (Wasabi object retrieval — S3-compatible, path-style).
    implementation(platform("software.amazon.awssdk:bom:2.31.74"))
    implementation("software.amazon.awssdk:s3")

    // Shared tenant-isolation primitives (TenantAwareDataSource / TenantGucState).
    implementation(project(":shared:java-shared"))

    // Jackson + Kotlin module for (de)serialising the event payload.
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    // Flyway (production Postgres migration of the capture schema).
    implementation("org.springframework.boot:spring-boot-flyway")
    implementation("org.flywaydb:flyway-core:13.12.2")
    implementation("org.flywaydb:flyway-database-postgresql:13.12.2")
    implementation("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.kafka:spring-kafka-test")
    testImplementation("io.mockk:mockk:1.14.12")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("com.h2database:h2")
}

// JDK 25 target comes from the root jvmToolchain(25) — no kotlinOptions DSL here
// (kotlinOptions is a hard error in Kotlin 2.3 / Gradle 9).

tasks.withType<Test> {
    useJUnitPlatform()
}
