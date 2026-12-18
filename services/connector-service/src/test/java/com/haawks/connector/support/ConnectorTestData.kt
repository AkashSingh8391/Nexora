package com.haawks.connector.support

import java.io.File
import java.util.UUID

/**
 * Shared test identifiers (Sprint 5 connector slice). Same convention as
 * capture-service's [com.haawks.capture.support.TestData]: fixed UUID-ish
 * strings so one test's residue can never be mistaken for another's (the
 * in-memory H2 is shared across the module's test classes in one JVM).
 */
object ConnectorTestData {
    const val TENANT = "11111111-1111-1111-1111-111111111111"
    const val OTHER_TENANT = "33333333-3333-3333-3333-333333333333"

    const val FIRM = "22222222-2222-2222-2222-222222222222"
    const val OTHER_FIRM = "44444444-4444-4444-4444-444444444444"

    /** A live client + its matter file (the bulk-import destination). */
    const val CLIENT = "81111111-1111-1111-1111-111111111111"
    const val CLIENT_FILE = "66666666-6666-6666-6666-666666666666"

    /** The acting staff user (audit actor_type = USER). */
    const val USER = "91111111-1111-1111-1111-111111111111"

    /** A document id for handoff-level tests. */
    const val DOC = "55555555-5555-5555-5555-555555555555"

    /** The `local_folder` demo source's base dir (relative to the test
     *  JVM's working dir — the service module's build dir; see
     *  application-test.yml + each test class's property override). */
    const val SOURCE_BASE = "build/connector-test-source-base"

    fun u(value: String): UUID = UUID.fromString(value)

    /**
     * Create the on-disk consent tree for the `local_folder` source and
     * return it. [SOURCE_BASE] is relative to the test JVM's working dir
     * (the service module dir) — the SAME relative form the Spring tests
     * bind to `haawks.connector.source-base-dir` — and on-disk state
     * does not reset between test classes in one JVM, so every class's
     * @AfterEach must remove the tree and the next class's @BeforeEach
     * must recreate it: a @Before/AfterEach pair, not a one-shot init.
     * Each returns the absolute dir; use the single-arg `File("$p/…")`
     * idiom on the result (the toolchain's platform table has no
     * `File(File, String)` candidate — see LocalFolderSourceTest).
     */
    fun prepareSourceBase(): File {
        val dir = File(SOURCE_BASE)
        require(dir.mkdirs() || dir.exists()) { "could not create the source fixture dir: $dir" }
        return dir.absoluteFile
    }

    fun deleteSourceBase() {
        File(SOURCE_BASE).deleteRecursively()
    }
}
