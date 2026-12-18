pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        maven { url = uri("https://repo.spring.io/milestone") }
        maven { url = uri("https://repo.spring.io/snapshot") }
    }
    // JDK toolchain auto-provisioning fallback (local JDK 25 is registered
    // via org.gradle.java.installations.paths, so this is rarely used).
    plugins {
        id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "haawks-decloud"

// Gradle 9 rejects `include` of a project directory that doesn't exist yet,
// so only include modules that have been scaffolded.
val servicesDir = file("services")
val sharedDir = file("shared")
listOf(
    "core-app",
    "identity-service",
    "capture-service",
    "connector-service",
    "audit-service",
    "billing-service",
    "retention-service",
    "admin-service",
).forEach { name ->
    if (File(servicesDir, name).isDirectory) include(":services:$name")
}
if (File(sharedDir, "java-shared").isDirectory) include(":shared:java-shared")
