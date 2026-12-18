package com.haawks.connector.local

import com.haawks.connector.spi.SourceConnector
import java.io.File
import java.time.Instant

/**
 * The demo source this slice ships — a SERVER-HOSTED folder the firm
 * consents to read. It is the reference implementation of the
 * [SourceConnector] SPI and is the concrete source the bulk-import and
 * backfill channels exercise without any external provider credentials:
 *
 *  - The "credential envelope" for a local folder is empty (there is no
 *    provider to authenticate); [authenticate] just confirms the consented
 *    [SourceConnector.Scope.root] is a directory this host can read.
 *  - [list] walks the rooted tree, stamping each file's provenance
 *    (its BASE-relative path as the item key + original path — [fetch]
 *    re-resolves keys under the base dir, so the key must carry the root
 *    segment whenever the scope is a sub-root). The `fileTypes` scope
 *    filter (lowercased extensions, no dot) applies to
 *    documents; a local folder exposes no [SourceConnector.SourceItem.Kind.CONTACT].
 *  - [fetch] reads one item back by its relative path.
 *
 * It is READ-ONLY exactly as the SPI requires — there is no write method.
 * The path is resolved UNDER the configured base dir
 * ([com.haawks.connector.config.ConnectorProperties.sourceBaseDir]); a
 * scope root that escapes it (via `..` or an absolute path) fails closed.
 */
class LocalFolderSource(private val baseDir: () -> String) : SourceConnector {

    companion object {
        const val SOURCE_TYPE = "local_folder"
    }

    override val sourceType = SOURCE_TYPE

    override fun authenticate(scope: SourceConnector.Scope, credential: SourceConnector.Envelope): SourceConnector.AuthResult {
        // No provider credential to verify for a local folder. The consent
        // check IS the path: the root must resolve to a readable dir under
        // the base, else the status probe reports a clean failure.
        val root = resolveRoot(scope)
            ?: return SourceConnector.AuthResult.Failure("consented root is not a readable directory under the source base", retryable = true)
        if (!root.isDirectory) {
            return SourceConnector.AuthResult.Failure("consented root does not exist: ${root.name}", retryable = true)
        }
        return SourceConnector.AuthResult.Ok(
            sourceDisplayName = root.name,
            reachableAt = Instant.now(),
            capabilities = listOf("documents:read", "backfill:read")
        )
    }

    override fun list(scope: SourceConnector.Scope, cursor: String?): SourceConnector.Page {
        val root = resolveRoot(scope) ?: return SourceConnector.Page(emptyList(), null)
        if (!root.isDirectory) return SourceConnector.Page(emptyList(), null)

        // The demo walk is single-shot: every file under the root in one
        // page (local trees are bounded by the firm's consent; a real SaaS
        // connector would page server-side). cursor is accepted but unused.
        //
        // Item keys are BASE-relative (NOT scope-root-relative): [fetch]
        // re-resolves keys under the base dir, so a key produced by this
        // walk must round-trip through it. A scope rooted at a sub-dir
        // keeps that sub-dir in every key — the backfill drain re-reads
        // the SAME item key against the SAME fetch and finds the bytes.
        // Item keys are the forward-slash (ZIP-entry) form of the path under
        // the base, so they round-trip through [fetch] on every platform:
        // Windows canonical paths use backslashes, which would not match a
        // ZIP entry key. [fetch] re-resolves under the base via File(base,key),
        // which accepts forward slashes on Windows too.
        val basePath = resolveBaseDir()!!.canonicalPath.replace('\\', '/')
        val docs = root.walkTopDown()
            .onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.canonicalFile.toPath().startsWith(root.toPath()) }
            .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.canonicalFile.toPath().startsWith(root.toPath()) }
            .asSequence()
            .filter { it.length() > 0 } // empty files are not documents
            .filter { extOk(it, scope) }
            .filter { sinceOk(it, scope) }
            .map { file ->
                // Normalise to forward slashes: these keys are later de-dup
                // keys and (for backfill) round-trip through a source walk,
                // so they must be platform-independent, not backslash on
                // Windows. [fetch] re-resolves via File(base, key), which
                // accepts forward slashes on every platform.
                val rel = file.canonicalPath.replace(File.separatorChar, '/')
                    .removePrefix(basePath.replace(File.separatorChar, '/'))
                    .trimStart('/')
                SourceConnector.SourceItem(
                    sourceRecordId = rel,
                    itemKey = rel,
                    name = file.name,
                    mimeType = null,
                    sizeBytes = file.length(),
                    originalPath = rel,
                    detail = mapOf("sha256" to file.inputStream().use { stream ->
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                        java.security.DigestInputStream(stream, digest).transferTo(java.io.OutputStream.nullOutputStream())
                        java.util.HexFormat.of().formatHex(digest.digest())
                    }),
                    lastModified = Instant.ofEpochMilli(file.lastModified()),
                    kind = SourceConnector.SourceItem.Kind.DOCUMENT,
                )
            }
            .toList()
        return SourceConnector.Page(docs, null)
    }

    override fun fetch(item: SourceConnector.SourceItem): SourceConnector.FetchedDocument {
        // item.itemKey is the relative path; re-resolve under the base
        // through the same escape-safe rule, then read it back.
        val base = resolveBaseDir()
            ?: throw IllegalStateException("source base dir is not configured")
        val file = File(base, item.itemKey)
        require(file.canonicalPath.startsWith(base.canonicalPath + File.separator)) {
            "item key escapes the source base (path traversal)"
        }
        if (!file.isFile) throw IllegalArgumentException("source file not found: ${item.itemKey}")
        val bytes = file.readBytes()
        return SourceConnector.FetchedDocument(
            bytes = bytes,
            mimeType = null,
            sourceRecordId = item.sourceRecordId,
            originalPath = item.originalPath,
        )
    }

    override fun fetchContacts(scope: SourceConnector.Scope, cursor: String?): SourceConnector.Page =
        SourceConnector.Page(emptyList(), null) // a folder has no contacts

    override fun pollEvents(scope: SourceConnector.Scope, since: Instant, cursor: String?): SourceConnector.Page =
        SourceConnector.Page(emptyList(), null) // the demo source has no event stream

    // ── path safety ───────────────────────────────────────────────────────

    /** The consented root, canonicalised UNDER the base dir (or null when
     *  the scope has no usable root / it escapes the base).
     *
     *  A RELATIVE scope root is resolved against the base dir (the consent
     *  shape — "the firm consented to `docs/invoices` under the drive");
     *  an absolute scope root is canonical as-is and must already sit under
     *  the base (a caller-supplied absolute path outside the base is the
     *  traversal vector, and fails closed). Both forms re-check the
     *  canonical containment before use. */
    private fun resolveRoot(scope: SourceConnector.Scope): File? {
        val base = resolveBaseDir() ?: return null
        val baseCanonical = base.canonicalPath + java.io.File.separator
        val raw = scope.root?.takeIf { it.isNotBlank() }
        val target = when {
            raw == null -> base
            java.io.File(raw).isAbsolute -> java.io.File(raw).canonicalFile
            else -> java.io.File(base, raw).canonicalFile // relative → under the base
        }
        // A root that resolves OUTSIDE the base is a scope that would let a
        // caller read arbitrary host paths — fail closed.
        val canonicalPath = target.canonicalPath
        if (canonicalPath != base.canonicalPath && !canonicalPath.startsWith(baseCanonical)) return null
        return target
    }

    private fun resolveBaseDir(): File? {
        val raw = baseDir().takeIf { it.isNotBlank() } ?: return null
        return File(raw).canonicalFile
    }

    private fun extOk(file: File, scope: SourceConnector.Scope): Boolean {
        if (scope.fileTypes.isEmpty()) return true
        val ext = file.extension.lowercase()
        return scope.fileTypes.any { it.equals(ext, ignoreCase = true) }
    }

    /** §6.6 "scoped by date range": the backfill walks files whose
     *  last-modified stamp is at or after [SourceConnector.Scope.since]
     *  (the consented date-range lower bound; null = no bound, walk all).
     *  The mtime is the source's own clock for "when this document
     *  changed" — the same field [SourceItem.lastModified] already reports
     *  in the provenance envelope. */
    private fun sinceOk(file: File, scope: SourceConnector.Scope): Boolean {
        val since = scope.since ?: return true
        return Instant.ofEpochMilli(file.lastModified()) >= since
    }
}
