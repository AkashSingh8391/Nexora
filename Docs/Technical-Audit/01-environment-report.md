# Audit environment

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

This audit used the working directory `X:\IAN\Haawks_decloud`. Git reported branch `develop` and HEAD `c215b7d`. A working-tree status check did not complete, so the results describe the files on disk. Reproducing them from that commit alone has not been established.

| Component | Setting used | Evidence |
|---|---|---|
| Java | Explicit JDK 25 for the build | The shell also exposes a JDK 21 installation. The successful run set JAVA_HOME to the installed JDK 25. |
| Gradle | Wrapper 9.9.1, offline dependency resolution | Wrapper configuration and executed build |
| Backend versions | Kotlin 2.3.21, Spring Boot 4.1.2, JVM target 25 | `gradle.properties` |
| Web runtime | Installed Node 26.13.1 with project dependencies already present | The default Node shim reported no active version. The test and build commands used the versioned installation. |
| Docker | Desktop Linux context | Compose rendered eight service definitions. Its running-service query returned an empty list for this Compose project. |

The build used the existing dependency cache. Installation from scratch, deployments and services outside this Compose project were outside this run.
