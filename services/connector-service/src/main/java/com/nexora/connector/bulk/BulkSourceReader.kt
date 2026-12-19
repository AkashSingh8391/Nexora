package com.nexora.connector.bulk

import com.nexora.connector.local.LocalFolderSource
import com.nexora.connector.spi.SourceConnector
import java.io.Closeable
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * The per-item byte source for a bulk run — the one seam the worker needs
 * to reach "the source bytes for item N" without knowing the channel:
 *
 *  - [ZipBulkReader]: an uploaded / staged ZIP archive (F5 §6.8). The
 *    item key IS the ZIP entry path, so the reader is a deterministic
 *    name → entry lookup.
 *  - [ConnectorBulkReader]: a connected source walked by its SPI
 *    [SourceConnector.list] (backfill, §6.7 — "pull a connected source's
 *    existing files into Haawks in bulk"). The item key is the source
 *    record id; the bytes come from [SourceConnector.fetch].
 *
 * The worker's per-item path is channel-agnostic: read → checksum-verify
 * → de-dup → capture handoff. A reader that cannot find the item reports
 * a clean null (terminal SKIPPED "source item no longer present"), and a
 * transient read failure throws [BulkReadException] (the item is re-queued
 * as RETRYABLE, not lost).
 */
interface BulkSourceReader : Closeable {
    /** The source bytes for [item], or null when the item is no longer
     *  present in the source (a file removed from a live folder between
     *  enqueue and drain — SKIPPED, not FAILED). */
    fun read(item: BulkImportStore.Item): ByteArray?
}

/** A transient read failure the item should be re-driven for (a file
 *  busy / IO hiccup), distinct from "the item is gone" (a null result). */
class BulkReadException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * F5 ZIP reader. [zip] is the staged archive (the upload flow moves the
 * MultipartFile into the staging dir; this reader keeps the [File] handle
 * for the run's life). Item keys are the entry paths AS ENQUEUED — the
 * same walk that created the run re-resolves them here, so a re-drive
 * reads the same bytes the first pass hashed.
 */
class ZipBulkReader(
    private val zip: File,
    private val tenantId: String,
    private val firmId: String
) : BulkSourceReader {

    override fun read(item: BulkImportStore.Item): ByteArray? = try {
        ZipFile(zip).use { archive ->
            val entry = archive.getEntry(item.itemKey)
                ?: archive.getEntry(item.itemKey.substringBefore('/', ""))
            if (entry == null) null else archive.getInputStream(entry).readBytes()
        }
    } catch (e: java.io.FileNotFoundException) {
        // The STAGED ARCHIVE itself is gone (an operator moved it / a
        // terminal cleanup raced a re-drive): no re-drive can recover a
        // missing source, so report "source item no longer present"
        // (terminal SKIPPED), not a retry.
        null
    } catch (e: java.io.IOException) {
        // A transient archive-read fault (corrupt entry, IO hiccup):
        // the item is re-queued RETRYABLE for the drain to re-drive.
        throw BulkReadException("ZIP read failed for ${item.itemKey}: ${e.message}", e)
    }

    override fun close() { /* the archive is closed per read (ZC-style); the
                             staged file is cleaned by the run's lifecycle */ }
}

/**
 * Backfill reader over a connected source (the SPI's [SourceConnector]).
 * [list] walked the consented [scope] at enqueue time (item key = the
 * source record id); [fetch] re-reads one item's bytes at drain time —
 * for the local-folder source that is the file under the base dir.
 */
class ConnectorBulkReader(
    private val connector: SourceConnector,
    private val scope: SourceConnector.Scope
) : BulkSourceReader {

    private val index by lazy {
        val files = mutableMapOf<String, SourceConnector.SourceItem>()
        var cursor: String? = null
        do {
            val page = connector.list(scope, cursor)
            page.items.forEach { files[it.itemKey] = it }
            cursor = page.nextCursor
        } while (cursor != null)
        files
    }

    fun path(key: String) = index[key]?.originalPath

    override fun read(item: BulkImportStore.Item): ByteArray? {
        val source = try {
            index[item.itemKey]
                ?: return null // the source no longer lists this item
        } catch (e: Exception) {
            throw BulkReadException("source list failed for backfill item ${item.itemKey}", e)
        }
        return try {
            connector.fetch(source).bytes
        } catch (e: Exception) {
            // A transient fetch failure is re-drivable; a genuinely-gone
            // file is "no longer present" (SKIPPED).
            if (e is IllegalArgumentException) null else throw BulkReadException(
                "source fetch failed for backfill item ${item.itemKey}", e
            )
        }
    }

    override fun close() {}
}
