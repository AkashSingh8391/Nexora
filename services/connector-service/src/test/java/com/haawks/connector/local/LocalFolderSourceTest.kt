package com.haawks.connector.local

import com.haawks.connector.spi.SourceConnector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File

/**
 * The demo source's path-safety guarantees (§6.9 read-only boundary +
 * "a consented root that escapes the base fails closed"). Pure
 * filesystem unit test — no Spring context, no DB: [LocalFolderSource]
 * is handed a base dir via its constructor lambda and every scope root
 * is either under it or rejected.
 */
class LocalFolderSourceTest {

    private lateinit var base: File
    private lateinit var outside: File
    private val source: LocalFolderSource by lazy { LocalFolderSource { base.absolutePath } }

    @BeforeEach
    fun setUp() {
        base = File(System.getProperty("java.io.tmpdir"), "haawks-connector-test-base-${java.util.UUID.randomUUID()}")
        outside = File(System.getProperty("java.io.tmpdir"), "haawks-connector-outside-${java.util.UUID.randomUUID()}")
        // The consented tree: base/invoices/*.pdf + a sibling file at the base root.
        // (String-path File ctors: the (File, String) overload does not
        // resolve under this toolchain's platform table.)
        File("${base.absolutePath}/invoices").mkdirs()
        File("${base.absolutePath}/invoices/invoice-001.pdf").writeText("inv-1")
        File("${base.absolutePath}/invoices/invoice-002.pdf").writeText("inv-2")
        File("${base.absolutePath}/notes.txt").writeText("a note")
        // A secret OUTSIDE the base — no scope may ever reach it.
        outside.mkdirs()
        File("${outside.absolutePath}/secret.txt").writeText("must-stay-secret")
    }

    @AfterEach
    fun tearDown() {
        base.deleteRecursively()
        outside.deleteRecursively()
    }

    private fun scope(root: String? = null, fileTypes: Set<String> = emptySet()) =
        SourceConnector.Scope(root = root, fileTypes = fileTypes)

    // ── authenticate: the consent check ───────────────────────────────────

    @Test
    fun `a sub-root scope authenticates and lists only its own tree`() {
        assertTrue(source.authenticate(scope("invoices"), SourceConnector.Envelope("")) is SourceConnector.AuthResult.Ok)

        val page = source.list(scope("invoices"), null)
        assertEquals(
            setOf("invoices/invoice-001.pdf", "invoices/invoice-002.pdf"),
            page.items.map { it.itemKey }.toSet(),
            "item keys are BASE-relative so fetch round-trips on re-drive"
        )
    }

    @Test
    fun `the base scope itself authenticates and lists the whole tree`() {
        assertTrue(source.authenticate(scope(null), SourceConnector.Envelope("")) is SourceConnector.AuthResult.Ok)
        assertEquals(3, source.list(scope(null), null).items.size) // 2 pdfs + notes.txt
    }

    @Test
    fun `a scope root that traverses the base via dotdot fails closed`() {
        // "invoices/../../.." canonicalises to a dir ABOVE the base — the
        // classic consent-escape. The containment check must refuse it.
        val result = source.authenticate(scope("invoices/../../.."), SourceConnector.Envelope(""))
        assertTrue(result is SourceConnector.AuthResult.Failure, "a dotdot escape must fail closed")
        assertEquals(emptyList<SourceConnector.SourceItem>(), source.list(scope("invoices/../../.."), null).items)
    }

    @Test
    fun `an absolute scope root outside the base fails closed`() {
        val result = source.authenticate(scope(outside.absolutePath), SourceConnector.Envelope(""))
        assertTrue(result is SourceConnector.AuthResult.Failure, "absolute paths must stay under the base")
        assertEquals(emptyList<SourceConnector.SourceItem>(), source.list(scope(outside.absolutePath), null).items)
    }

    @Test
    fun `an absolute scope root under the base is allowed`() {
        val target = File("${base.absolutePath}/invoices").canonicalFile
        val result = source.authenticate(scope(target.absolutePath), SourceConnector.Envelope(""))
        assertTrue(result is SourceConnector.AuthResult.Ok, "an absolute sub-root under the base is a valid consent")
    }

    @Test
    fun `a scope root that does not exist reports a clean retryable failure`() {
        val result = source.authenticate(scope("no-such-dir"), SourceConnector.Envelope(""))
        val failure = result as SourceConnector.AuthResult.Failure
        assertTrue(failure.retryable, "a missing root is a state that can come back")
    }

    // ── fetch: per-item path safety ───────────────────────────────────────

    @Test
    fun `fetch round-trips a listed item`() {
        val item = source.list(scope("invoices"), null).items.single { it.name == "invoice-001.pdf" }
        // JUnit's generic assertEquals compares byte[] by reference — use
        // the deep-comparison overload (the content is what fetch promised).
        assertArrayEquals("inv-1".toByteArray(), source.fetch(item).bytes)
    }

    @Test
    fun `a fetch item key that traverses the base is rejected`() {
        val evil = SourceConnector.SourceItem(
            sourceRecordId = "evil",
            itemKey = "../${outside.name}/secret.txt",
            name = "secret.txt",
            mimeType = null,
            sizeBytes = 10,
            originalPath = "evil",
            lastModified = null,
            kind = SourceConnector.SourceItem.Kind.DOCUMENT,
        )
        assertThrows<IllegalArgumentException> { source.fetch(evil) }
    }

    @Test
    fun `fetch of a missing item is a clean IllegalArgumentException, not a crash`() {
        val gone = SourceConnector.SourceItem(
            sourceRecordId = "gone",
            itemKey = "invoices/nope.pdf",
            name = "nope.pdf",
            mimeType = null,
            sizeBytes = null,
            originalPath = "invoices/nope.pdf",
            lastModified = null,
            kind = SourceConnector.SourceItem.Kind.DOCUMENT,
        )
        assertThrows<IllegalArgumentException> { source.fetch(gone) }
    }

    // ── file-type filter + read-only boundary ─────────────────────────────

    @Test
    fun `a since date-range bound narrows the walk to files changed after it`() {
        // §6.6 "scoped by date range": a consented `since` stamp excludes
        // files whose last-modified is BEFORE it; a null bound walks all.
        val oldFile = File("${base.absolutePath}/old-2019.txt")
        oldFile.writeText("a 2019 file")
        oldFile.setLastModified(java.time.Instant.parse("2019-06-01T00:00:00Z").toEpochMilli())

        val all = source.list(SourceConnector.Scope(), null).items.map { it.name }.toSet()
        assertEquals(setOf("invoice-001.pdf", "invoice-002.pdf", "notes.txt", "old-2019.txt"), all)

        val sincePage = source.list(SourceConnector.Scope(since = java.time.Instant.parse("2020-01-01T00:00:00Z")), null)
        assertEquals(
            setOf("invoice-001.pdf", "invoice-002.pdf", "notes.txt"),
            sincePage.items.map { it.name }.toSet(),
            "a file changed before the bound is out of the sweep"
        )
    }

    @Test
    fun `the fileTypes scope filter narrows the walk`() {
        // The base walk (root = null) sees the two invoices' pdfs + notes.txt.
        val all = source.list(scope(null), null).items.map { it.name }.toSet()
        assertEquals(setOf("invoice-001.pdf", "invoice-002.pdf", "notes.txt"), all)

        val pdfs = source.list(scope(null, setOf("pdf")), null).items.map { it.name }.toSet()
        assertEquals(setOf("invoice-001.pdf", "invoice-002.pdf"), pdfs)
    }

    @Test
    fun `empty files are not documents`() {
        File("${base.absolutePath}/empty.bin").writeText("")
        assertEquals(0, source.list(scope(null), null).items.count { it.name == "empty.bin" })
    }

    @Test
    fun `the SPI is read-only by construction`() {
        // §6.9: there is no method on the interface that writes to the
        // source — assert the surface, not a promise.
        val methods = SourceConnector::class.java.methods.map { it.name }
        assertTrue(
            listOf("create", "write", "delete", "update", "send", "draft").none { it in methods },
            "the SPI must expose no write method; the interface surface is: $methods"
        )
    }
}
