package com.nexora.connector.handoff

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * The durable CAPTURE handoff — where a connector/bulk item becomes a
 * document in the EXISTING pipeline, source-agnostic from here on.
 *
 * One [registerAndEnqueue] call is one transaction (the caller's): a new
 * `files` + `file_versions` row, a `document_captures` row registered
 * CAPTURED (the item's bytes are already stored + sha256-verified by the
 * caller — the same invariant core-app's `registerDocumentCapture`
 * enforces), and a `document.captured` outbox row. All three commit or
 * roll back together, so a CAPTURED document without its durable event —
 * or an event without its document row — can never exist (the P0-1
 * consistency rule). core-app's OutboxDispatcher then delivers the outbox
 * row to `nexora.documents.captured`; the capture-service pipeline
 * (fetch → sha256 cross-check → processing) consumes it EXACTLY like the
 * upload channel. No new producer, no new consumer, no pipeline bypass.
 *
 * De-duplication is the caller's decision (it checks [firmHasSha256] and
 * records SKIPPED items); this class always registers a FRESH document —
 * re-registering the same (document, version) is structurally
 * impossible anyway (V31's unique index + ON CONFLICT).
 *
 * Tenant scoping: every statement is WHERE-scoped to the acting
 * tenant+firm (the V32 FORCE-RLS posture is the second layer on
 * Postgres; on the H2 test mirror the WHERE clause is the whole story).
 */
class CaptureHandoff(private val jdbc: NamedParameterJdbcTemplate) {

    companion object {
        const val UPLOAD_SOURCE = "connector_import"
        private const val AGGREGATE_DOCUMENT = "document"
        private const val EVENT_TYPE_DOCUMENT_CAPTURED = "document.captured"
    }

    /**
     * The outbox payload is EXACTLY the shared [com.nexora.shared.event.
     * DocumentCapturedEvent] field set — the same keys core-app's
     * ClientFileService enqueues (that producer's comment: "any extra key
     * here would surface as a new wire field"). `capturedAt` travels as
     * an ISO-8601 STRING: the outbox payload is JSONB-serialised by a
     * mapper WITHOUT JavaTimeModule, so java.time values cannot be
     * stored directly; the dispatcher's parseInstant() converts it back
     * to the wire Instant.
     */
    data class RegisteredCapture(
        val documentId: UUID,
        val version: Int,
        val storageKey: String,
        val eventId: UUID
    )

    private val log = LoggerFactory.getLogger(CaptureHandoff::class.java)
    private val mapper = jacksonObjectMapper()

    /**
     * Register a freshly-stored document + enqueue its capture event, in
     * the caller's transaction. The [documentId] is the caller's fresh
     * UUID (never an existing one: a fresh bulk item is a new document,
     * content-hash de-duplication was the caller's job before this call).
     *
     * [clientFileId] is the capture-destination decision: a LIVE client
     * file for the manual/exception lane, or NULL for matching-driven
     * captures (V7) — the document lands in the firm-level general inbox
     * (the same NULL-client-file lane core-app's inbox uploads use since
     * V32) and the capture pipeline's matching + confidence evaluation
     * decides its client file later. NULL here is NOT the final filing
     * destination — the storage key and the capture registry only say
     * WHERE THE BYTES LIVE, never whose document this is.
     */
    fun registerAndEnqueue(
        tenantId: UUID,
        firmId: UUID,
        clientFileId: UUID?,
        documentId: UUID,
        originalName: String,
        mimeType: String?,
        sizeBytes: Long,
        sha256: String,
        storageKey: String,
        originalPath: String? = null
    ): RegisteredCapture {
        val safeName = originalName.replace(Regex("""[\\/:*?"<>]"""), "_").take(500)
        // §6.4 provenance envelope + §6.7 "original paths preserved … used
        // as a classification hint": the item's original folder path lands
        // in `original_name` (distinct from the display `filename`). A
        // null [originalPath] falls back to [originalName] — the pre-
        // envelope behaviour — so callers that carry no path keep working.
        val originalPathValue = (originalPath ?: originalName).take(500)
        val eventId = UUID.randomUUID()
        val capturedAt = Instant.now()

        jdbc.update(
            """
            INSERT INTO tenant_common.files
              (id, tenant_id, firm_id, client_file_id, filename, original_name,
               mime_type, size_bytes, sha256, storage_key, storage_backend,
               version, is_latest, uploaded_at)
            VALUES
              (:id, :tid, :fid, :cfid, :filename, :originalName,
               :mime, :size, :sha, :key, 'wasabi', 1, TRUE, NOW())
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", documentId)
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("cfid", clientFileId)
                .addValue("filename", safeName)
                .addValue("originalName", originalPathValue)
                .addValue("mime", mimeType)
                .addValue("size", sizeBytes)
                .addValue("sha", sha256)
                .addValue("key", storageKey)
        )
        jdbc.update(
            """
            INSERT INTO tenant_common.file_versions
              (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_at)
            VALUES
              (:id, :fileId, 1, :filename, :storageKey, :size, :sha, NOW())
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("fileId", documentId)
                .addValue("filename", safeName)
                .addValue("storageKey", storageKey)
                .addValue("size", sizeBytes)
                .addValue("sha", sha256)
        )

        // The capture registry row: registered CAPTURED directly (the
        // bytes are already stored + verified by the caller, so unlike
        // the upload channel there is no PENDING→verify step).
        //
        // A PLAIN INSERT (no ON CONFLICT): each item registers a FRESH
        // documentId, so the (document_id, version) unique index can
        // never actually collide — a double-register is structurally
        // impossible here. H2 (even in PostgreSQL mode) does not parse
        // ON CONFLICT (the same reason capture-service's job store uses a
        // plain INSERT + DuplicateKeyException catch), so the portable
        // form is a plain INSERT on both backends.
        // (id is bound explicitly — the H2 test mirror has no
        // gen_random_uuid(); the production DDL accepts the same bind.)
        jdbc.update(
            """
            INSERT INTO tenant_common.document_captures
              (id, tenant_id, firm_id, document_id, client_file_id, version,
               original_name, mime_type, size_bytes, sha256, storage_key,
               storage_backend, upload_source, status, captured_at)
            VALUES
              (:capId, :tid, :fid, :did, :cfid, 1,
               :name, :mime, :size, :sha, :key,
               'wasabi', :source, 'CAPTURED', NOW())
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("capId", UUID.randomUUID())
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("did", documentId)
                .addValue("cfid", clientFileId)
                .addValue("name", originalPathValue)
                .addValue("mime", mimeType)
                .addValue("size", sizeBytes)
                .addValue("sha", sha256)
                .addValue("key", storageKey)
                .addValue("source", UPLOAD_SOURCE)
        )

        // The outbox enqueue (V11 shape — the dispatcher's claim/finish
        // machinery moves this row: PENDING → PROCESSING → SENT / RETRY /
        // FAILED). Portable check-then-insert: Postgres's partial-unique
        // index (`idx_outbox_unprocessed_event`) keeps a live unprocessed
        // event per (event_type, aggregate_id) impossible, and this check
        // gives the H2 test mirror (which cannot model the partial index)
        // the same guarantee. A re-enqueue of the same document id can
        // only happen from a second item — impossible (each item's
        // documentId is a fresh UUID), so the check-then-insert inside
        // the item transaction is race-free here by construction.
        // The payload mirrors core-app's DOCUMENT_CAPTURED field set: a
        // NULL client file (an unassigned / matching-driven capture, V7)
        // OMITS the key — the consumer's null-tolerant parse treats it as
        // "no pre-assigned client, run matching" (the general-inbox lane).
        val payloadMap = mutableMapOf<String, Any?>(
            "eventId" to eventId.toString(),
            "eventType" to "DOCUMENT_CAPTURED",
            "tenantId" to tenantId.toString(),
            "firmId" to firmId.toString(),
            "documentId" to documentId.toString(),
            "storageKey" to storageKey,
            "sha256" to sha256,
            "contentType" to mimeType,
            "fileSize" to sizeBytes,
            "capturedAt" to capturedAt.toString()
        )
        clientFileId?.let { payloadMap["clientFileId"] = it.toString() }
        val payload = mapper.writeValueAsString(payloadMap)
        val existing = jdbc.query(
            """
            SELECT 1 FROM tenant_common.outbox_events
            WHERE event_type = :eventType AND aggregate_id = :aggId
              AND published = FALSE AND status NOT IN ('FAILED', 'SKIPPED')
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("eventType", EVENT_TYPE_DOCUMENT_CAPTURED)
                .addValue("aggId", documentId)
        ) { _, _ -> 1 }
        if (existing.isEmpty()) {
            // Untyped JDBC parameters allow PostgreSQL to infer JSONB and H2 to infer TEXT.
            jdbc.update(
                """
                INSERT INTO tenant_common.outbox_events
                  (id, tenant_id, aggregate_type, aggregate_id, event_type, payload, headers,
                   published, status)
                VALUES (:outId, :tenantId, :aggType, :aggId, :eventType,
                        :payload, :headers, FALSE, 'PENDING')
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("outId", UUID.randomUUID())
                    .addValue("tenantId", tenantId)
                    .addValue("aggType", AGGREGATE_DOCUMENT)
                    .addValue("aggId", documentId)
                    .addValue("eventType", EVENT_TYPE_DOCUMENT_CAPTURED)
                    .addValue("payload", payload, java.sql.Types.OTHER)
                    .addValue("headers", "{}", java.sql.Types.OTHER)
            )
        } else {
            log.debug("capture event for document {} already queued (outbox); reusing the live row", documentId)
        }

        return RegisteredCapture(documentId, 1, storageKey, eventId)
    }

    /** Content-hash de-duplication (§6.7 "de-duplicate during backfill so
     *  a file already captured is not stored or versioned twice"): any
     *  LIVE file in this firm with this sha256 means the content is
     *  already under management — the item is SKIPPED, not re-stored. */
    fun firmHasSha256(tenantId: UUID, firmId: UUID, sha256: String): Boolean {
        val rows = jdbc.query(
            "SELECT 1 FROM tenant_common.files " +
                "WHERE tenant_id = :tid AND firm_id = :fid AND sha256 = :sha AND deleted_at IS NULL",
            MapSqlParameterSource()
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("sha", sha256)
        ) { _, _ -> 1 }
        return rows.isNotEmpty()
    }

    /** The destination client file must be LIVE in this tenant+firm — a
     *  foreign id finds nothing and the run is refused at create time. */
    fun clientFileExists(tenantId: UUID, firmId: UUID, clientFileId: UUID): Boolean =
        jdbc.query(
            "SELECT 1 FROM tenant_common.client_files " +
                "WHERE id = :id AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL",
            MapSqlParameterSource()
                .addValue("id", clientFileId)
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
        ) { _, _ -> 1 }.isNotEmpty()

    /** SHA-256 hex over [bytes] (the capture-time integrity check, §6.6
     *  "verify integrity (checksum) on every captured file"). */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
