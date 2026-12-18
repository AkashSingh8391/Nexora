plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Sprint 5 slice 1: staff-facing REST facade (connection registry + bulk
    // import). Same JWT-gated pattern as capture-service's review facade —
    // the acting tenant/firm come ONLY from the verified identity-service
    // token (one shared HMAC secret), never from headers.
    implementation("org.springframework.boot:spring-boot-starter-web")
    // Same JWT library + version as core-app/identity-service/capture-service
    // so one shared HMAC secret verifies all services' tokens.
    implementation("com.auth0:java-jwt:4.4.0")
    // JDBC access for the connection registry + the bulk-import work queue
    // (this service's V1/V2) + the durable outbox capture handoff
    // (core-app's V1/V11 outbox_events).
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // AWS SDK v2 — F5 bulk import uploads the extracted source bytes to the
    // SAME Wasabi bucket core-app/capture-service use (path-style).
    implementation(platform("software.amazon.awssdk:bom:2.31.74"))
    implementation("software.amazon.awssdk:s3")

    // Shared tenant-isolation primitives + audit hash-chain helpers.
    implementation(project(":shared:java-shared"))

    // Jackson + Kotlin module (scope envelopes, JSONB payload binds).
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    // Flyway (V32 connector/bulk-import schema lives in core-app's
    // migration set — the shared DB keeps one ordered history; this
    // service runs the same migrations core-app does, see
    // DataSourcesConfig's verifyTables).
    implementation("org.springframework.boot:spring-boot-flyway")
    implementation("org.flywaydb:flyway-core:13.12.2")
    implementation("org.flywaydb:flyway-database-postgresql:13.12.2")
    implementation("org.postgresql:postgresql")

    // (Credential-envelope encryption is JCE AES-GCM — no extra dependency;
    // see [com.haawks.connector.cred.CredentialEnvelope].)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.mockk:mockk:1.14.12")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("com.h2database:h2")
}

// JDK 25 target comes from the root jvmToolchain(25) — no kotlinOptions DSL here
// (kotlinOptions is a hard error in Kotlin 2.3 / Gradle 9).

tasks.withType<Test> {
    useJUnitPlatform()
}
