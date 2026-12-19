package com.nexora.connector.bulk

import com.nexora.connector.config.ConnectorProperties
import com.nexora.connector.handoff.CaptureHandoff
import com.nexora.connector.registry.ConnectorRegistry
import com.nexora.connector.registry.ScopeCodec
import com.nexora.connector.storage.DocumentStorage
import com.nexora.connector.store.ConnectionStore
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The per-item capture path — the channel-agnostic half of F5. Given one
 * claimed [BulkImportStore.Item] + its run's [BulkSourceReader], it runs:
 *
 *   1. read the item's source bytes ([reader.read]) — null when the item
 *      is no longer in the source (terminal SKIPPED "source item gone"),
 *      a [BulkReadException] when the read failed transiently (the item
 *      is re-queued as RETRYABLE, prefix `STORAGE_`, so the drain re-drives it);
 *   2. compute the capture-time sha256 (§6.6 "verify integrity on every
 *      captured file");
 *   3. de-duplicate by content hash against everything already captured
 *      in this firm ([CaptureHandoff.firmHasSha256]) → SKIPPED when the
 *      content is already under management (never stored twice);
 *   4. the durable handoff ([CaptureHandoff.registerAndEnqueue]): files +
 *      document_captures + outbox, ONE transaction;
 *   5. finish the item + bump the run's reconciliation counters.
 *
 * Every step is [com.nexora.shared.tenant.TenantContext]-scoped by the
 * caller (the drain runner / the request path bind it to the item's
 * tenant+firm before calling [runClaimedItems]); the item row carries
 * both. A per-item failure NEVER fails the run (§6.6 "nothing fails
 * silently") — it lands on the item's status + the run's `failed`
 * counter, and the run still reports.
 */
@Component
class BulkImportWorker(
    private val store: BulkImportStore,
    private val handoff: CaptureHandoff,
    private val storage: DocumentStorage,
    private val connectionStore: ConnectionStore,
    private val registry: ConnectorRegistry,
    private val tx: TransactionTemplate,
    private val props: ConnectorProperties
) {
    private val log = LoggerFactory.getLogger(BulkImportWorker::class.java)

    /**
     * Run every item in a claimed batch (the drain path). The caller has
     * already bound [com.nexora.shared.tenant.TenantContext] to the
     * claim's tenant+firm; each item's handoff re-scopes its writes to
     * that tenant+firm, and [store.finishItem] re-checks the tenant.
     * Returns the number of items driven to a terminal state this call.
     *
     * The run itself only goes terminal in [maybeComplete] when EVERY
     * item is terminal AND no RETRYABLE failed item remains re-drivable
     * — a terminal (attempts-exhausted) FAILED item still blocks
     * COMPLETED: it's counted in `failed`, the run reports it, and a firm
     * re-drives or dismisses it explicitly. A per-item failure NEVER
     * fails the run (§6.6 "nothing fails silently").
     */
    fun runClaimedItems(claim: BulkImportStore.DrainedClaim): Int {
        // Flip the run RUNNING (idempotent) then re-read it fresh — markRunning
        // only stamps the row, it returns nothing.
        store.markRunning(claim.tenantId, claim.runId)
        val run = store.run(claim.tenantId, claim.runId)

        // ONE source reader for the whole batch: a BULK run's staged ZIP is
        // resolved once and reused for every item in the claim.
        val reader = readerFor(run)

        for (item in claim.items) {
            runItem(run, item, reader)
        }
        maybeComplete(claim.tenantId, claim.runId)
        return claim.items.size
    }

    /**
     * Drive the run terminal when it is actually done: every item in a
     * terminal state (pending == 0) AND no RETRYABLE failed item remains
     * re-drivable under the attempt cap. A run that still has retryable
     * items stays RUNNING — the drain finishes those next tick (and, on the
     * native Postgres path, the re-drive is what clears them). A terminal
     * (attempts-exhausted) FAILED item does NOT block completion: it is
     * counted in `failed`, the run COMPLEtes and the report lists it
     * (§6.6 "nothing fails silently" — failures are surfaced, not hidden).
     */
    private fun maybeComplete(tenantId: java.util.UUID, runId: java.util.UUID) {
        val run = store.run(tenantId, runId)
        if (run.status != BulkImportStore.RUN_RUNNING || run.pending != 0) return
        if (store.hasRedrivableItems(tenantId, runId, props.bulk.maxItemRetries)) return
        // completeRun is guarded on status = RUNNING, so when this run is
        // read RUNNING above, a terminal read below means THIS call made
        // the transition (a second worker's tick is a no-op, not a
        // re-flip) — clean up the BULK run's staged archive here, for the
        // same reason driveRun does it on the request lane: a terminal
        // run's archive has served its purpose, and no re-drive reads it
        // (the drain only re-drives QUEUED/RUNNING runs).
        store.completeRun(tenantId, runId, error = null)
        if (run.sourceKind == "BULK" && store.run(tenantId, runId).status != BulkImportStore.RUN_RUNNING) {
            run.sourcePath?.let { path ->
                runCatching { java.io.File(path).delete() }
                    .onFailure { log.warn("bulk: could not delete staged archive $path", it) }
            }
        }
    }

    /**
     * One item: read → verify → de-dup → handoff → finish. Terminal
     * outcomes (CAPTURED / SKIPPED / terminal-FAILED) finish the item;
     * a RETRYABLE read/storage failure re-queues it.
     */
    fun runItem(run: BulkImportStore.Run, item: BulkImportStore.Item, reader: BulkSourceReader?) {
        if (reader == null) return markItemGone(run, item)
        val bytes: ByteArray? = try {
            reader.read(item)
        } catch (e: BulkReadException) {
            log.warn("bulk-item {} read failed (retryable): {}", item.itemKey, e.message)
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_FAILED, null, "STORAGE_READ_FAILED: ${e.message?.take(200)}")
            return
        }

        if (bytes == null) {
            // The source item is no longer present — a content decision,
            // not a transfer fault: SKIPPED, terminal.
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_SKIPPED, null, "SOURCE_ITEM_GONE")
            return
        }

        // 2) capture-time checksum (§6.6).
        val sha = handoff.sha256Hex(bytes)
        val path = (reader as? ConnectorBulkReader)?.path(item.itemKey) ?: item.itemKey
        // §4/§7: the format gate the walk's detection queued — an
        // unsupported document (the walk stamped its item with the
        // "UNSUPPORTED" marker instead of a content hash) is terminal-
        // SKIPPED with the clear reason, never stored and NEVER sent to
        // the OCR extractor (a bare .zip container is the textbook case:
        // the extractor's "unsupported file type" terminal is exactly the
        // inbox row this gate prevents).
        if (item.sha256 == "UNSUPPORTED") {
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_SKIPPED, null,
                BulkFormatSupport.skipReason(item.fileName ?: path))
            log.info("bulk-item {} unsupported format — skipped ({})", item.itemKey,
                BulkFormatSupport.skipReason(item.fileName ?: path))
            return
        }
        if (item.sha256 != null && !sha.equals(item.sha256, ignoreCase = true)) {
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_FAILED, null,
                "CHECKSUM_MISMATCH: ${path.take(420)}")
            return
        }

        // 3) content-hash de-dup: the content is already under management
        //    in this firm → SKIPPED, not stored twice.
        if (handoff.firmHasSha256(run.tenantId, run.firmId, sha)) {
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_SKIPPED, null, "CONTENT_ALREADY_CAPTURED")
            log.info("bulk-item {} de-duplicated (sha256 already in firm)", item.itemKey)
            return
        }

        // 4) the durable handoff (files + document_captures + outbox), one
        //    transaction. The storage upload happens BEFORE the commit, so
        //    a committed CAPTURED document always has its object; if the
        //    storage upload itself fails, NOTHING is committed (the item
        //    is re-queued, no orphan object is recorded as a document).
        val documentId = UUID.randomUUID()
        // The destination segment of the storage key: the run's client file
        // when it is a destination run (the manual/exception lane), the
        // firm-level "inbox" segment when it is a matching-driven run
        // (V7) — the same convention core-app's general-inbox uploads use.
        // The key is where the BYTES live; it is NOT the final filing
        // destination (matching + confidence decide that per document).
        val destinationSegment = run.clientFileId?.toString() ?: "inbox"
        val storageKey = "${run.tenantId}/${run.firmId}/$destinationSegment/$documentId-${sanitize(item.fileName ?: item.itemKey)}"
        try {
            storage.upload(storageKey, bytes.inputStream(), bytes.size.toLong(), item.mimeType ?: "application/octet-stream")
        } catch (e: Exception) {
            log.warn("bulk-item {} storage upload failed (retryable): {}", item.itemKey, e.message)
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_FAILED, null, "STORAGE_UPLOAD_FAILED: ${e.message?.take(200)}")
            return
        }

        try {
            tx.execute {
                val registered = handoff.registerAndEnqueue(
                    tenantId = run.tenantId,
                    firmId = run.firmId,
                    clientFileId = run.clientFileId,
                    documentId = documentId,
                    originalName = item.fileName ?: item.itemKey,
                    mimeType = item.mimeType,
                    sizeBytes = bytes.size.toLong(),
                    sha256 = sha,
                    storageKey = storageKey,
                    // §6.4/§6.7 provenance: the item's ORIGINAL PATH — the
                    // folder-relative entry path (a dragged folder keeps its
                    // own root segment; a backfill item's base-relative
                    // source key) — preserved in the document record and
                    // available downstream as the classification hint.
                    originalPath = path
                )
                store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_CAPTURED, registered.documentId, null)
                null
            }
        } catch (e: Exception) {
            // A handoff/commit failure: the object is stored but not
            // registered. Delete the orphan (compensation) and re-queue
            // the item RETRYABLE — nothing is recorded as a document that
            // the pipeline can't find.
            runCatching { storage.delete(storageKey) }
            log.error("bulk-item {} handoff failed (retryable): {}", item.itemKey, e.message, e)
            // STORAGE_ prefix = RETRYABLE (the drain re-drives it); the
            // description after the colon says WHAT failed.
            store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_FAILED, null, "STORAGE_HANDOFF_FAILED: ${e.message?.take(200)}")
            return
        }

        log.info("bulk-item {} captured as document {} ({} bytes)", item.itemKey, documentId, bytes.size)
    }

    private fun markItemGone(run: BulkImportStore.Run, item: BulkImportStore.Item) {
        log.info("bulk-item {} source unavailable — skipped", item.itemKey)
        store.finishItem(run.tenantId, run.id, item.id, BulkImportStore.ITEM_SKIPPED, null, "SOURCE_UNAVAILABLE")
    }

    /**
     * The run's source reader, resolved ONCE per batch (see
     * [runClaimedItems]): a BULK run's staged ZIP (F5) or, for a backfill
     * run, the connected source's [ConnectorBulkReader] (re-read at drain
     * time — the scope is the connection row's stored consent). A run whose
     * source can't be resolved (missing staged archive, unknown source
     * type, no live connection) returns null: its items land SKIPPED
     * "source unavailable" rather than failing the batch — a re-drive
     * (re-upload / reconnect) recovers them.
     */
    private fun readerFor(run: BulkImportStore.Run): BulkSourceReader? = when (run.sourceKind) {
        "BULK" -> {
            val path = run.sourcePath ?: return null
            runCatching { ZipBulkReader(java.io.File(path), run.tenantId.toString(), run.firmId.toString()) }.getOrNull()
        }
        "CONNECTOR_BACKFILL" -> {
            // A backfill run's `source_name` carries the source_type (the
            // connected source being backfilled); its scope is the
            // connection row's stored consent, re-read here at drain time.
            val sourceType = run.sourceName ?: return null
            val conn = runCatching { connectionStore.get(run.firmId, sourceType) }.getOrNull()
                ?: return null
            if (conn.status != "CONNECTED") return null
            runCatching {
                ConnectorBulkReader(registry.get(sourceType), ScopeCodec.decode(conn.scope))
            }.getOrNull()
        }
        else -> null
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>]"""), "_").take(100).ifBlank { "document" }
}
