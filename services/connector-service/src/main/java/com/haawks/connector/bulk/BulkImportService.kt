package com.haawks.connector.bulk

import com.haawks.connector.audit.ConnectorAuditRecorder
import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.handoff.CaptureHandoff
import com.haawks.connector.registry.ConnectorRegistry
import com.haawks.connector.registry.ScopeCodec
import com.haawks.connector.saas.ProviderBackfillSupport
import com.haawks.connector.store.ConnectionStore
import com.haawks.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * The F5 bulk-channel operations — the "import a folder/ZIP into the
 * pipeline" + "backfill a connected source" surface. Each operation is:
 *
 *   1. STAGE (ZIP only) — the archive is written to the service's
 *      staging dir under a fresh `<runSeed>.zip` name;
 *   2. WALK — the source's items are enumerated and enqueued as
 *      [BulkImportStore.QueuedItem]s on a durable run row (the resumable
 *      queue — a crashed import resumes from here, never from memory);
 *   3. DRIVE — the claimable items are re-driven inline on the calling
 *      thread (the request-driven primary path; the scheduled drain is
 *      the recovery path for what a crash left behind).
 *
 * Every step runs under a [TenantContext] bound to the ACTING firm's
 * tenant+firm (the controller publishes them from the verified JWT), so
 * every store read/write is RLS-scoped on Postgres and the H2 mirror's
 * WHERE-scoping on the test profile. A foreign client-file id or source
 * type is refused up front, not written and cleaned up later.
 */
@Service
class BulkImportService(
    private val tx: org.springframework.transaction.support.TransactionTemplate,
    private val store: BulkImportStore,
    private val worker: BulkImportWorker,
    private val handoff: CaptureHandoff,
    private val connectionStore: ConnectionStore,
    private val registry: ConnectorRegistry,
    private val audit: ConnectorAuditRecorder,
    private val props: ConnectorProperties,
    /** The §6.6 contact-first step (client files from the Xero contact
     *  list) + the §6.4 event poll — run BEFORE the document walk on the
     *  connector-backfill channel (the PRD's explicit order). */
    private val providerSupport: ProviderBackfillSupport
) {
    private val log = LoggerFactory.getLogger(BulkImportService::class.java)

    /** The outcome of an import / backfill: the run's live report. */
    data class DriveOutcome(val report: Map<String, Any?>, val newDocuments: Int)

    // ── F5 ZIP import ───────────────────────────────────────────────────────

    /**
     * Stage + enqueue + drive one uploaded ZIP. [zipBytes] is the archive
     * read into memory by the web layer (bounded by [maxZipBytes] BEFORE
     * this call — a too-large archive is a 413, never a staged 0-byte
     * run). The staging file is the run's source: re-drives read it, and
     * it is deleted when the run goes terminal.
     *
     * [clientFileId] is the OPTIONAL destination decision (the same two
     * lanes as the matching-driven backfill, V7): present → the
     * manual/exception lane (every captured item lands in that client
     * file, validated live here); absent → the items are captured
     * UNASSIGNED (the firm-level general-inbox lane) and the capture
     * pipeline's own classification + matching + confidence evaluation
     * decides each document's client. The archive's folder paths travel
     * with every document as classification hints, never as client
     * evidence.
     */
    fun importZip(
        tenantId: UUID,
        firmId: UUID,
        clientFileId: UUID?,
        sourceName: String?,
        zipBytes: ByteArray,
        actorUserId: String?
    ): DriveOutcome {
        require(zipBytes.isNotEmpty()) { "empty ZIP upload" }
        require(zipBytes.size.toLong() <= props.bulk.maxZipBytes) {
            "ZIP exceeds the ${props.bulk.maxZipBytes} byte import limit"
        }
        return importStaged(tenantId, firmId, clientFileId, sourceName, stageZip(tenantId, firmId, zipBytes), actorUserId)
    }

    internal fun importStaged(tenantId: UUID, firmId: UUID, clientFileId: UUID?, sourceName: String?,
                              staged: File, actorUserId: String?): DriveOutcome {
        // The destination guard reads the tenant-RLS'd client_files table —
        // it must run UNDER the tenant context (the GUC/RLS layer on
        // Postgres; WHERE-scoping on the H2 mirror), or the read fails
        // closed for a perfectly valid client file. A NULL destination
        // (the matching-driven lane) has nothing to validate — the
        // pipeline resolves the client per document instead.
        val destinationLive = clientFileId?.let { cfid ->
            withTenant(tenantId, firmId) { handoff.clientFileExists(tenantId, firmId, cfid) }
        } ?: true
        if (!destinationLive) staged.delete()
        require(destinationLive) {
            "client file $clientFileId is not a live client file in this firm — the import destination is refused"
        }


        val run = withTenant(tenantId, firmId) {
            // A structurally-unreadable archive (a truncated / non-ZIP
            // byte stream) is rejected as a 400 with a clear reason — never
            // a raw ZipException 500 (the chunked path already maps the
            // same fault; this keeps the direct-upload path on the same
            // contract). The staged file is deleted on any walk failure.
            val items = try {
                walkZip(staged)
            } catch (e: java.util.zip.ZipException) {
                staged.delete()
                throw IllegalArgumentException("Invalid ZIP archive: ${e.message?.take(200)}", e)
            } catch (e: Exception) {
                staged.delete(); throw e
            }
            tx.execute { store.createRun(
                tenantId = tenantId,
                firmId = firmId,
                sourceName = sourceName ?: staged.name,
                sourceKind = "BULK",
                clientFileId = clientFileId,
                sourcePath = staged.absolutePath,
                items = items
            ) }!!
        }

        withTenant(tenantId, firmId) {
            audit.record(
                action = ConnectorAuditRecorder.Actions.BULK_CREATED,
                resourceType = "bulk_import",
                details = mapOf(
                    "import_id" to run.id.toString(),
                    // null = matching-driven (general-inbox) run, V7.
                    "client_file_id" to clientFileId?.toString(),
                    "source" to (sourceName ?: staged.name),
                    "kind" to "BULK",
                    "items" to run.total
                ),
                actorUserId = actorUserId,
                resourceId = run.id.toString()
            )
        }

        log.info("bulk: firm $firmId staged ZIP $staged.name with {} item(s) → run {}", run.total, run.id)
        val outcome = driveRun(tenantId, firmId, run.id, actorUserId, before = run)
        log.info("bulk: run {} → {} ({} captured, {} skipped, {} failed)",
            run.id, outcome.report["status"], outcome.report["captured"], outcome.report["skipped"], outcome.report["failed"])
        return outcome
    }

    /** Stage [zipBytes] to a fresh `<tenant>/<firm>/<seed>.zip` under the
     *  configured staging dir (created on demand). The path is the run's
     *  `source_path` for its whole life. */
    private fun stageZip(tenantId: UUID, firmId: UUID, zipBytes: ByteArray): File {
        val dir = File(props.bulk.stagingDir, "$tenantId/$firmId").apply { mkdirs() }
        val seed = UUID.randomUUID()
        val staged = File(dir, "$seed.zip")
        staged.writeBytes(zipBytes)
        return staged
    }

    /**
     * Walk the staged archive into queue items (the enqueue half of
     * de-duplication: the content-hash is stamped at walk time, so the
     * drain's capture-time cross-check verifies the SAME bytes it will
     * store, §6.6). Directory entries are skipped; an item key IS the
     * entry path AS STORED in the archive (a dragged folder keeps its
     * own root segment — [ZipBulkReader] resolves it exactly at
     * re-drive time), so a re-drive reads the same entry the first
     * pass hashed.
     *
     * The walk also rejects the whole archive — BEFORE any run row exists
     * — when it contains an unsafe entry path (§3 "ZIP Slip /
     * path-traversal protection": the item key IS the provenance path, so
     * a traversal entry could not ride through as a classification hint):
     *  - a relative `..` segment (classic ZIP Slip — the key is used to
     *    build storage keys and re-read entry lookups, never to write to
     *    the filesystem, but the run must not record it as a path at all);
     *  - an absolute path (`/etc/x`) or a Windows-style path
     *    (`C:\...`, a backslash anywhere) — neither is a portable
     *    archive entry, and keeping one would make the provenance path
     *    ambiguous;
     *  - an archive with no file entries at all (§3 "empty archives are
     *    handled safely" — not a silent zero-item COMPLETED run).
     * A rejection is an [IllegalArgumentException] (a 400 BAD_REQUEST,
     * never a 500) and the staged file is deleted by the caller's catch.
     *
     * §2 hardening (the bomb + caps family, all BEFORE any run exists):
     *  - an ENCRYPTED entry is refused up front (the channel has no key:
     *    the reader would fail per item and the run would never drain —
     *    a clean 400 names the fault instead);
     *  - the per-entry DECODED size is capped ([maxEntryBytes] — the walk
     *    counts the stream, so a high-ratio store is caught, not the
     *    compressed size), the ARCHIVE's total decoded bytes are capped
     *    ([maxTotalExtractedBytes]), and the file-entry count is capped
     *    ([maxArchiveEntries]);
     *  - each entry is FORMAT-DETECTED from its leading bytes
     *    ([BulkFormatSupport] — signature-first, never extension alone):
     *    a supported document is queued with its detected [mime_type]
     *    (§3 "the detected file type"), an UNSUPPORTED one (a bare .zip
     *    container, an .exe, …) is queued with a `UNSUPPORTED_FORMAT:`
     *    skip marker — the [BulkImportWorker] lands it terminal-SKIPPED
     *    with the clear §7 reason, and the §8 report counts it; it is
     *    never stored as a document nor sent to the OCR extractor.
     */
    private fun walkZip(staged: File): List<BulkImportStore.QueuedItem> {
        val entries = mutableListOf<BulkImportStore.QueuedItem>()
        val paths = mutableSetOf<String>()
        val buffer = ByteArray(65536)
        val hex = java.util.HexFormat.of()
        var totalExtracted = 0L
        // §2: an encrypted (password-protected) archive is refused BEFORE
        // the streaming walk — the channel holds no key and the
        // [ZipBulkReader] would fail every item of the run, so a clean 400
        // wins over a queue that could never drain. The standard JDK's
        // ZipEntry does not expose the central-directory flag bits, but a
        // [java.util.zip.ZipFile] read does: getInputStream on an
        // encrypted entry throws ZipException("password-protected") — the
        // probe below catches exactly that (a genuinely CORRUPT entry is
        // refused too: "Invalid ZIP entry", a 400, never a 500).
        java.util.zip.ZipFile(staged).use { archive ->
            val it = archive.entries()
            while (it.hasMoreElements()) {
                val e = it.nextElement()
                if (e.isDirectory) continue
                try {
                    archive.getInputStream(e).close()
                } catch (zz: java.util.zip.ZipException) {
                    require(zz.message?.contains("password", ignoreCase = true) == true) {
                        "Invalid ZIP entry: ${e.name.take(200)}"
                    }
                    throw java.lang.IllegalArgumentException(
                        "Encrypted ZIP entry: ${e.name.take(200)} — password-protected archives are not supported"
                    )
                }
            }
        }
        ZipInputStream(staged.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.isDirectory) continue
                require(entries.size < props.bulk.maxArchiveEntries) {
                    "Archive exceeds the ${props.bulk.maxArchiveEntries}-file import limit"
                }
                val name = entry.name
                require(paths.add(name)) { "Duplicate ZIP entry: ${name.take(200)}" }
                require(!name.contains("..")) {
                    "Unsafe ZIP entry (path traversal): ${name.take(200)}"
                }
                require(!name.startsWith('/') && !name.startsWith('\\')) {
                    "Unsafe ZIP entry (absolute path): ${name.take(200)}"
                }
                require(!name.any { it == '\\' }) {
                    "Unsafe ZIP entry (non-portable path): ${name.take(200)}"
                }
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                var head = ByteArray(0)
                var size = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    require(size <= props.bulk.maxEntryBytes) {
                        "Archive entry exceeds the ${props.bulk.maxEntryBytes} byte extraction limit: ${name.take(200)}"
                    }
                    totalExtracted += n
                    require(totalExtracted <= props.bulk.maxTotalExtractedBytes) {
                        "Archive exceeds the ${props.bulk.maxTotalExtractedBytes} byte total-extraction limit (zip-bomb guard)"
                    }
                    if (head.size < 16) {
                        val take = minOf(n, 16 - head.size)
                        val merged = head.copyOf(16)
                        System.arraycopy(buffer, 0, merged, head.size, take)
                        head = merged
                    }
                    digest.update(buffer, 0, n)
                }
                // §2/§3: detect the format from the entry's own bytes
                // (signature-first) and stamp the item's mime_type; the
                // unsupported marker is the SKIPPED item's queue flag —
                // a null mime + null sha means "skip terminal at drain".
                val mime = BulkFormatSupport.mimeOf(name.substringAfterLast('/'), head)
                entries += BulkImportStore.QueuedItem(
                    itemKey = name,
                    fileName = name.substringAfterLast('/'),
                    mimeType = mime,
                    sizeBytes = size,
                    sha256 = if (mime == null) "UNSUPPORTED" else hex.formatHex(digest.digest())
                )
            }
        }
        require(entries.isNotEmpty()) { "The archive contains no files" }
        return entries
    }

    // ── connector backfill (§6.7) ─────────────────────────────────────────

    /**
     * Pull a CONNECTED source's existing files into the firm (the backfill
     * channel). The source is the connection row's consented scope, re-read
     * through the SPI's [SourceConnector.list] walk (paged until cursor
     * null). Content-hash de-duplication happens at drain time — a file
     * already captured is SKIPPED, not stored twice (§6.7).
     */
    private fun folderOf(path: String?) = path.orEmpty().substringBeforeLast('/', "")

    fun discover(tenantId: UUID, firmId: UUID, sourceType: String): Map<String, Int> = withTenant(tenantId, firmId) {
        val connector = registry.get(sourceType)
        val conn = connectionStore.get(firmId, sourceType)
        require(conn != null && conn.status == ConnectionStore.STATUS_CONNECTED) { "Reconnect this source first" }
        val scope = ScopeCodec.decode(conn.scope)
        val counts = sortedMapOf<String, Int>()
        var cursor: String? = null
        do {
            val page = connector.list(scope, cursor)
            page.items.forEach { item ->
                val folder = folderOf(item.originalPath)
                counts[folder] = (counts[folder] ?: 0) + 1
            }
            cursor = page.nextCursor
        } while (cursor != null)
        counts
    }

    /**
     * [clientFileId] is the OPTIONAL destination decision (V7, matching-
     * driven backfill):
     *  - present → the manual/exception lane (unchanged behaviour): every
     *    captured item lands in that client file, validated live here;
     *  - absent → the items are captured UNASSIGNED (files.client_file_id
     *    NULL, the firm-level general-inbox lane) and the capture pipeline's
     *    own classification + matching + confidence evaluation decides
     *    each document's client: a single high-confidence match auto-files,
     *    everything else lands in the staff review queue. The source folder
     *    is only a classification hint, never conclusive client evidence.
     */
    fun backfill(
        tenantId: UUID,
        firmId: UUID,
        sourceType: String,
        clientFileId: UUID?,
        actorUserId: String?,
        folders: Set<String>? = null,
        checkpoint: MutableSet<String>? = null
    ): DriveOutcome {
        require(folders == null || folders.isNotEmpty()) { "Select at least one folder" }
        // The destination guard applies to the manual lane only: a present
        // clientFileId must be a LIVE client file of this firm (the same
        // fail-closed check as before). A matching-driven backfill (NULL)
        // has no destination to validate — the pipeline resolves it per
        // document instead.
        clientFileId?.let { cfid ->
            val destinationLive = withTenant(tenantId, firmId) {
                handoff.clientFileExists(tenantId, firmId, cfid)
            }
            require(destinationLive) {
                "client file $cfid is not a live client file in this firm — the backfill destination is refused"
            }
        }
        // Unknown source type is refused FIRST (a 404 UNKNOWN_SOURCE, not a
        // "connect it first" error): the registry is the source-of-truth
        // for what this deployment can backfill at all.
        val connector = registry.get(sourceType)
        val conn = withTenant(tenantId, firmId) { connectionStore.get(firmId, sourceType) }
            ?: throw IllegalArgumentException("no $sourceType connection for this firm — connect it first")
        require(conn.status == ConnectionStore.STATUS_CONNECTED) {
            "$sourceType connection is ${conn.status}, not CONNECTED — reconnect it before backfilling"
        }
        val scope = ScopeCodec.decode(conn.scope)

        // §6.6 "client files are created for every contact in the connected
        // Xero BEFORE document backfill begins": the contact-first step runs
        // HERE, ahead of the document walk. It is source-agnostic — a file
        // only source (Drive / Dropbox / M365 / local_folder) exposes no
        // contact list, so the walk is a clean zero; only Xero creates
        // client files. §6.4 lands the source's connector events (the Xero
        // invoice-status minimum) in the same pass, de-duplicated by
        // (firm, event_key) so a re-backfill records nothing twice.
        if (props.saas.xeroCreateClientFilesFromContacts) {
            val clientsCreated = providerSupport.provisionClientFiles(tenantId, firmId, sourceType)
            if (clientsCreated > 0) {
                log.info("backfill: firm $firmId $sourceType created {} client file(s) before the document walk", clientsCreated)
            }
        }
        val eventsRecorded = providerSupport.recordEvents(
            tenantId = tenantId,
            firmId = firmId,
            sourceType = sourceType,
            since = scope.since ?: java.time.Instant.EPOCH
        )
        if (eventsRecorded > 0) log.info("backfill: firm $firmId $sourceType recorded {} connector event(s)", eventsRecorded)

        val seen = mutableSetOf<String>()
        val items = withTenant(tenantId, firmId) {
            val out = mutableListOf<BulkImportStore.QueuedItem>()
            var cursor: String? = null
            do {
                val page = connector.list(scope, cursor)
                out += page.items.filter { folders == null || folderOf(it.originalPath) in folders }.filter { item ->
                    if (checkpoint == null) return@filter true
                    val version = item.detail["sha256"] ?: item.lastModified ?: return@filter true
                    val key = handoff.sha256Hex(listOf(item.itemKey, version, item.sizeBytes).joinToString("\u0000").toByteArray())
                    seen.add(key)
                    key !in checkpoint
                }.map {
                    BulkImportStore.QueuedItem(
                        itemKey = it.itemKey,
                        fileName = it.name,
                        mimeType = it.mimeType,
                        sizeBytes = it.sizeBytes,
                        sha256 = it.detail["sha256"] as? String // streaming backfill — capture-time cross-check
                    )
                }
                cursor = page.nextCursor
            } while (cursor != null)
            out
        }

        if (checkpoint != null && checkpoint.isNotEmpty() && items.isEmpty()) {
            checkpoint.retainAll(seen)
            return DriveOutcome(emptyMap(), 0)
        }
        val run = withTenant(tenantId, firmId) {
            tx.execute { store.createRun(
                tenantId = tenantId,
                firmId = firmId,
                sourceName = sourceType,
                sourceKind = "CONNECTOR_BACKFILL",
                clientFileId = clientFileId,
                sourcePath = null,
                items = items
            ) }!!
        }

        withTenant(tenantId, firmId) {
            audit.record(
                action = ConnectorAuditRecorder.Actions.BULK_CREATED,
                resourceType = "bulk_import",
                details = mapOf(
                    "import_id" to run.id.toString(),
                    // null = matching-driven (unassigned) run, V7.
                    "client_file_id" to clientFileId?.toString(),
                    "source" to sourceType,
                    "kind" to "CONNECTOR_BACKFILL",
                    "items" to run.total
                ),
                actorUserId = actorUserId,
                resourceId = run.id.toString()
            )
        }

        log.info(
            "backfill: firm $firmId $sourceType → {} item(s) → run {} ({})",
            items.size, run.id, if (clientFileId == null) "matching-driven (unassigned)" else "destination $clientFileId"
        )
        val result = driveRun(tenantId, firmId, run.id, actorUserId, before = run)
        if (checkpoint != null && result.report["failed"] == 0 && result.report["pending"] == 0) {
            checkpoint.clear()
            checkpoint.addAll(seen)
        }
        return result
    }

    // ── the inline drive (request-driven primary path) ───────────────────

    /**
     * Re-drive a run's claimable items inline, batch by batch, until none
     * remain (or the attempt cap stops a retryable item). Called right
     * after a create (importZip / backfill) and by the resume endpoint.
     * [before] is the pre-drive run snapshot: when the drive takes the run
     * terminal, the completion is sealed into the audit chain HERE (the
     * background drain never audits — its ticks are SYSTEM and the chain
     * records user-driven outcomes).
     */
    fun driveRun(
        tenantId: UUID,
        firmId: UUID,
        runId: UUID,
        actorUserId: String?,
        before: BulkImportStore.Run? = null
    ): DriveOutcome {
        val pre = before ?: withTenant(tenantId, firmId) { store.run(tenantId, runId) }
        require(pre.firmId == firmId) { "Unknown import" }
        val cap = props.bulk.maxItemRetries
        val batch = props.bulk.drainBatchSize
        val staleAfter = Duration.ofMillis(props.bulk.staleAfterMillis)

        // The INLINE lane: claim only stale QUEUED items (crash recovery
        // of unprocessed work). RETRYABLE-FAILED items belong to the DRAIN
        // lane (its ticks ARE the backoff intervals) — re-claiming them
        // here would burn the attempt cap with no waiting between tries.
        withTenant(tenantId, firmId) {
            var guard = 0
            while (guard++ < 1000) {
                val claimable = store.claimStaleItems(tenantId, runId, batch, staleAfter, cap, includeRetryable = false)
                if (claimable.isEmpty()) break
                worker.runClaimedItems(BulkImportStore.DrainedClaim(tenantId, firmId, runId, claimable))
            }
        }

        if (pre.total == 0 && pre.status == BulkImportStore.RUN_QUEUED) withTenant(tenantId, firmId) {
            store.markRunning(tenantId, runId)
            store.completeRun(tenantId, runId, null)
        }
        val after = withTenant(tenantId, firmId) { store.run(tenantId, runId) }
        val newDocuments = after.captured - pre.captured
        val becameTerminal =
            after.status in listOf(BulkImportStore.RUN_COMPLETED, BulkImportStore.RUN_FAILED) &&
                pre.status !in listOf(BulkImportStore.RUN_COMPLETED, BulkImportStore.RUN_FAILED)
        if (becameTerminal) {
            withTenant(tenantId, firmId) {
                audit.record(
                    action = if (after.status == BulkImportStore.RUN_COMPLETED)
                        ConnectorAuditRecorder.Actions.BULK_COMPLETED
                    else
                        ConnectorAuditRecorder.Actions.BULK_FAILED,
                    resourceType = "bulk_import",
                    details = mapOf(
                        "import_id" to runId.toString(),
                        "status" to after.status,
                        "captured" to after.captured,
                        "skipped" to after.skipped,
                        "failed" to after.failed
                    ),
                    actorUserId = actorUserId,
                    resourceId = runId.toString()
                )
            }
            // A terminal BULK run's staged archive has served its purpose
            // (a re-import stages a fresh one) — delete it now.
            after.sourcePath?.let { path ->
                runCatching { File(path).delete() }
                    .onFailure { log.warn("bulk: could not delete staged archive $path", it) }
            }
        }
        return DriveOutcome(withTenant(tenantId, firmId) { store.reconciliationReport(tenantId, runId) }, newDocuments)
    }

    /** The resume endpoint's operation: re-drive a run's claimable items
     *  (a crash-recovery on the request side; the scheduled drain is the
     *  unattended half of the same recovery). */
    fun resume(tenantId: UUID, firmId: UUID, runId: UUID, actorUserId: String?): DriveOutcome =
        driveRun(tenantId, firmId, runId, actorUserId)

    /** The run's reconciliation report (§6.8 "list pending-review and
     *  failed items in a report") — one indexed read of the run + its
     *  failed/skipped items. */
    fun report(tenantId: UUID, firmId: UUID, runId: UUID, actorUserId: String?): Map<String, Any?> =
        withTenant(tenantId, firmId) {
            require(store.run(tenantId, runId).firmId == firmId) { "Unknown import" }
            store.reconciliationReport(tenantId, runId)
        }

    // ── context ───────────────────────────────────────────────────────────

    /** Run [block] with the acting tenant+firm bound (the RLS/GUC layer's
     *  whole story on Postgres; WHERE-scoping on the H2 mirror). */
    private inline fun <T> withTenant(tenantId: UUID, firmId: UUID, block: () -> T): T {
        TenantContext.set(tenantId.toString(), firmId.toString())
        return try {
            block()
        } finally {
            TenantContext.clear()
        }
    }
}
