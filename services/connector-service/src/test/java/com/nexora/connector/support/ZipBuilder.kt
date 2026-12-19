package com.nexora.connector.support

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A tiny in-memory ZIP builder for the bulk-import tests (no filesystem
 * fixtures). [entries] maps entry path → bytes; the returned archive is
 * what [com.nexora.connector.bulk.BulkImportService.importZip] stages.
 *
 * A shared-root shape (drag-drop folder: every entry under one common
 * directory) is built via [withCommonRoot] to exercise the prefix-free
 * normalisation in the walk.
 */
object ZipBuilder {

    fun build(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((path, bytes) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** [entries] keyed relative to a common root dir [root] (the
     *  drag-drop-folder shape — the walk normalises these to prefix-free). */
    fun withCommonRoot(root: String, entries: Map<String, ByteArray>): ByteArray =
        build(entries.mapKeys { (k, _) -> "$root/$k" })
}
