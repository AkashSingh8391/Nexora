plugins {
    kotlin("jvm")
    kotlin("plugin.spring") apply false
    id("org.springframework.boot") apply false
    id("io.spring.dependency-management") apply false
}

dependencies {
    // shared lib has no Spring dependency — just pure Kotlin
}

// JDK target is set by the root build's jvmToolchain(25) (HDC-ARCH-002 §15).
// No kotlinOptions block: the DSL is deprecated-error in Kotlin 2.3.

tasks.named<org.gradle.api.tasks.bundling.Jar>("jar") {
    enabled = true
}
