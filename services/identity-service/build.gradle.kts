plugins {
    kotlin("jvm")
    kotlin("plugin.spring")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    // springdoc 3.x is the Spring Boot 4 line (§15: OpenAPI docs stay pinned in code)
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.2.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.auth0:java-jwt:4.4.0")
    implementation("org.mindrot:jbcrypt:0.4")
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

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.mockk:mockk:1.14.12")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
}

// JDK 25 target comes from the root jvmToolchain(25) — no kotlinOptions DSL here
// (kotlinOptions is a hard error in Kotlin 2.3 / Gradle 9).

tasks.withType<Test> {
    useJUnitPlatform()
}
