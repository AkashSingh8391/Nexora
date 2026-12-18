
import org.gradle.api.tasks.testing.Test

// Pinned version baseline — HDC-ARCH-002 v2.3 §15 (16 Nov 2026).
// Boot 4.1.x manages the Spring library set; Kotlin 2.3.x is configured to
// target Java 25 (the project's LTS runtime).
plugins {
    kotlin("jvm") version "2.3.21" apply false
    kotlin("plugin.spring") version "2.3.21" apply false
    id("org.springframework.boot") version "4.1.2" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
}

allprojects {
    group = "com.haawks"
    version = "0.1.0-SNAPSHOT"

    repositories {
        mavenCentral()
    }
}

tasks.register("clean", Delete::class) {
    delete(layout.buildDirectory)
}

subprojects {
    // Drive BOTH the Java and Kotlin toolchains to JDK 25 so the Kotlin
    // compiler forks on a real JDK 25 (required to emit class-file v69).
    // The local JDK is registered via org.gradle.java.installations.paths, so
    // Gradle detects it without a download. JDK 21 stays available on the box.
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure(org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension::class.java) {
            jvmToolchain(25)
        }
    }

    // ── .env loading (dependency-free dotenv for bootRun) ────────────────
    // Layers root .env, then this project's own .env (project wins).
    // Real environment variables ALWAYS win over .env values, so
    // CI/containers/one-off overrides keep working unchanged.
    plugins.withId("org.springframework.boot") {
        tasks.named("bootRun", org.springframework.boot.gradle.tasks.run.BootRun::class.java).configure {
            environment(loadDotEnv(rootProject, this@subprojects))
        }
    }
}

/**
 * Parse KEY=VALUE .env files into a map for bootRun's process environment.
 * Later files override earlier ones; existing OS env vars are dropped from
 * the map so the real environment always takes precedence.
 * Missing files are fine (no-op).
 */
fun loadDotEnv(root: org.gradle.api.Project, project: org.gradle.api.Project): Map<String, String> {
    val files = listOfNotNull(
        root.rootProject.file(".env"),
        project.file(".env")
    ).filter { it.exists() }

    val merged = LinkedHashMap<String, String>()
    for (f in files) {
        f.readLines().forEach { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@forEach
            val eq = t.indexOf('=')
            if (eq <= 0) return@forEach
            val key = t.substring(0, eq).trim()
            val value = t.substring(eq + 1).trim().removePrefix("\"").removeSuffix("\"")
            merged[key] = value
        }
    }
    // Real env vars win: drop any .env key the OS already provides.
    return merged.filterKeys { it !in System.getenv() }
}

tasks.withType<Test>().configureEach {
    systemProperty(
        "wasabi.it.enabled",
        System.getProperty("wasabi.it.enabled") ?: "false"
    )
}
