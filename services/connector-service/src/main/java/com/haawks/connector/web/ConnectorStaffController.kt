package com.haawks.connector.web

import com.haawks.connector.bulk.BulkImportService
import com.haawks.connector.registry.ConnectorRegistry
import com.haawks.connector.registry.ConnectorService
import com.haawks.connector.saas.ProviderBackfillSupport
import com.haawks.connector.store.ConnectResult
import com.haawks.shared.tenant.TenantContext
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import java.time.Instant
import java.util.UUID

/**
 * The staff-facing REST facade over the connection registry + the F5
 * bulk channel (Sprint 5 slice 1). The API surface the frontend / staff
 * UIs call; it requires Firm Admin access and binds the acting
 * tenant/firm ONLY from the verified JWT ([JwtContextFilter]) and then
 * runs the SAME service calls + RLS-scoped store SQL as the pipeline
 * does. No tenant/firm headers are ever read.
 *
 * Endpoints (all require a valid Bearer token):
 *  GET  /api/v1/staff/connectors                     the built-in source types
 *  GET  /api/v1/staff/connectors/status               the firm's connections
 *  POST /api/v1/staff/connectors/connect              connect / reconnect / re-scope
 *  POST /api/v1/staff/connectors/{sourceType}/probe   re-probe one source now
 *  POST /api/v1/staff/connectors/{sourceType}/disconnect  revoke consent (credential wiped)
 *  POST /api/v1/staff/connectors/{sourceType}/backfill    pull the source into one client file
 *  POST /api/v1/staff/connectors/{sourceType}/provision-clients  §6.6: client files from the source's contact list
 *  POST /api/v1/staff/connectors/{sourceType}/poll-events     §6.4: land the source's connector events
 *  POST /api/v1/staff/bulk-imports                   stage + drive one ZIP (F5)
 *  POST /api/v1/staff/bulk-imports/{runId}/resume    re-drive a run's claimable items
 *  GET  /api/v1/staff/bulk-imports/{runId}           the reconciliation report
 */
@RestController
@RequestMapping("/api/v1/staff")
class ConnectorStaffController(
    private val properties: com.haawks.connector.config.ConnectorProperties,
    private val oauth: com.haawks.connector.saas.ProviderOAuth,
    private val connectors: ConnectorService,
    private val bulk: BulkImportService,
    private val automatic: com.haawks.connector.bulk.AutomaticCapture,
    private val registry: ConnectorRegistry,
    /** The §6.6 contact-first + §6.4 event-landing operations (the
     *  provider-specific backfill half that runs AROUND the document walk). */
    private val providerSupport: ProviderBackfillSupport,
    private val jdbc: org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
) {

    // ── connection registry ─────────────────────────────────────────────

    @ModelAttribute
    fun requireAdmin(request: HttpServletRequest) {
        actingTenant(request)
        actingFirm(request)
        actingUser(request)
        if (request.getAttribute("jwt.role") != "FIRM_ADMIN") throw ConnectorAccessDenied("Firm Admin access required")
    }

    private fun approved(request: HttpServletRequest): Boolean = withActingContext(request) { approvedInContext(request) }

    private fun approvedInContext(request: HttpServletRequest): Boolean =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tenant_common.firms WHERE tenant_id = :tenant AND id = :firm AND verification_status = 'APPROVED'",
            mapOf("tenant" to UUID.fromString(actingTenant(request)), "firm" to UUID.fromString(actingFirm(request))),
            Long::class.java
        ) == 1L

    private fun requireApproval(request: HttpServletRequest) {
        if (!approved(request)) throw ConnectorAccessDenied("Firm verification required before capture")
    }

    @GetMapping("/connectors")
    fun supported(request: HttpServletRequest): Map<String, Any?> = mapOf(
        "captureAllowed" to approved(request),
        "sourceTypes" to registry.supported(),
        "connect" to "/api/v1/staff/connectors/connect",
        "note" to """
            the bulk channel (F5) runs on every registered source type — the
            local_folder base + the SaaS providers (microsoft365, xero,
            googledrive, dropbox) where the deployment has them enabled.
            A SaaS backfill runs the contact-first client-file step
            (Xero, before the document walk) and records the source's
            connector events (invoice status) in the same pass.
        """.trimIndent()
    )

    @GetMapping("/connectors/status")
    fun status(request: HttpServletRequest): List<Map<String, Any?>> =
        withActingContext(request) {
            connectors.status(actingUser(request)).map { row ->
                row + ("automatic" to automatic.status(UUID.fromString(actingTenant(request)),
                    UUID.fromString(actingFirm(request)), row["sourceType"].toString()))
            }
        }

    @PostMapping("/connectors/{sourceType}/stop-capture")
    fun stopCapture(@PathVariable sourceType: String, request: HttpServletRequest): Map<String, Boolean> {
        automatic.stop(UUID.fromString(actingTenant(request)), UUID.fromString(actingFirm(request)), sourceType)
        return mapOf("stopped" to true)
    }

    private fun owner(request: HttpServletRequest) = listOf(actingTenant(request), actingFirm(request), actingUser(request))

    @PostMapping("/connectors/{sourceType}/authorize")
    fun authorize(@PathVariable sourceType: String, request: HttpServletRequest): Map<String,String> {
        registry.get(sourceType)
        return mapOf("url" to oauth.start(sourceType, owner(request)))
    }

    data class Callback(val code: String, val state: String)

    @PostMapping("/connectors/oauth/complete")
    fun complete(@RequestBody callback: Callback, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val (type, secret) = oauth.finish(owner(request), callback.state, callback.code)
        val current = withActingContext(request) { connectors.status(actingUser(request)).firstOrNull { it["sourceType"] == type } }
        @Suppress("UNCHECKED_CAST")
        return connect(ConnectRequest(type, current?.get("sourceName") as? String,
            current?.get("scope") as? Map<String, Any?>, secret), request)
    }

    @PostMapping("/connectors/connect")
    fun connect(
        @RequestBody body: ConnectRequest,
        request: HttpServletRequest
    ): ResponseEntity<Map<String, Any?>> = withActingContext(request) {
        when (val result = connectors.connect(
            sourceType = body.sourceType,
            sourceName = body.sourceName,
            scope = body.scope ?: emptyMap(),
            credential = body.credential,
            actorUserId = actingUser(request)
        )) {
            is ConnectResult.Connected -> {
                stopCapture(body.sourceType, request)
                ResponseEntity.ok(
                    mapOf(
                        "connectionId" to result.connectionId.toString(),
                        "sourceType" to body.sourceType,
                        "reconnected" to result.reconnected,
                        "status" to "CONNECTED"
                    )
                )
            }
            is ConnectResult.Rejected ->
                // A terminal source-probe refusal (a scope the source
                // can't reach) is a 409 client-data problem; a missing
                // sealing key is a 503 deployment misconfiguration. The
                // reason text distinguishes them.
                if (result.reason.contains("sealing", ignoreCase = true))
                    ResponseEntity.status(503).body(mapOf("error" to "CREDENTIAL_SEALING_UNAVAILABLE", "reason" to result.reason))
                else
                    ResponseEntity.status(409).body(mapOf("error" to "CONNECT_REJECTED", "reason" to result.reason, "message" to (result.reason.takeIf { it.matches(Regex("DRIVE_[A-Z_]+")) } ?: "CONNECT_REJECTED")))
        }
    }

    @PostMapping("/connectors/{sourceType}/probe")
    fun probe(@PathVariable sourceType: String, request: HttpServletRequest): Map<String, Any?> =
        withActingContext(request) { connectors.probe(sourceType, actingUser(request)) }

    @PostMapping("/connectors/{sourceType}/disconnect")
    fun disconnect(@PathVariable sourceType: String, request: HttpServletRequest): Map<String, Any?> =
        withActingContext(request) {
            stopCapture(sourceType, request)
            val changed = connectors.disconnect(sourceType, actingUser(request))
            mapOf("sourceType" to sourceType, "disconnected" to changed, "status" to "DISCONNECTED")
        }

    // ── F5 bulk channel ──────────────────────────────────────────────────

    /**
     * Pull a CONNECTED source's existing files into [clientFileId]
     * (§6.7 backfill): discovery through the SPI's [list] walk, then the
     * durable per-item queue + the capture handoff, de-duplicated by
     * content hash (a file already captured is SKIPPED, not stored twice).
     */
    @GetMapping("/connectors/{sourceType}/sources")
    fun sources(@PathVariable sourceType: String, request: HttpServletRequest): List<Map<String, Any>> {
        requireApproval(request)
        return bulk.discover(UUID.fromString(actingTenant(request)), UUID.fromString(actingFirm(request)), sourceType)
            .map { (path, count) -> mapOf("path" to path, "count" to count) }
    }

    @PostMapping("/connectors/{sourceType}/backfill")
    fun backfill(
        @PathVariable sourceType: String,
        @RequestBody body: BackfillRequest,
        request: HttpServletRequest
    ): Map<String, Any?> {
        requireApproval(request)
        val checkpoint = if (body.automatic == true) mutableSetOf<String>() else null
        if (body.automatic == true) {
            require(automatic.eligible(UUID.fromString(actingTenant(request)), UUID.fromString(actingFirm(request)))) {
                "This worker is not configured for automatic capture in this firm"
            }
            require(!body.folders.isNullOrEmpty())
        }
        // V7 matching-driven: an absent clientFileId captures unassigned and
        // lets the pipeline's matching + confidence evaluation resolve each
        // document's client file; a present one is the manual destination.
        val destination = body.clientFileId?.takeIf { it.isNotBlank() }?.let { UUID.fromString(it) }
        val out = bulk.backfill(
            checkpoint = checkpoint,
            tenantId = UUID.fromString(actingTenant(request)),
            firmId = UUID.fromString(actingFirm(request)),
            sourceType = sourceType,
            clientFileId = destination,
            folders = body.folders,
            actorUserId = actingUser(request)
        )
        if (checkpoint != null && out.report["status"] == "COMPLETED" && out.report["failed"] == 0) {
            automatic.start(UUID.fromString(actingTenant(request)), UUID.fromString(actingFirm(request)),
                sourceType, destination, actingUser(request), body.folders!!,
                checkpoint, out.report["importId"]?.toString())
        }
        return mapOf("importId" to out.report["importId"], "report" to out.report, "newDocuments" to out.newDocuments)
    }

    /**
     * §6.6 "client files are created for every contact in the connected
     * Xero before document backfill begins": create a client party + file
     * for each of the source's contacts that has no client record yet.
     * Idempotent — a second call matches (no duplicates) rather than
     * recreates. A file-only source (Drive / Dropbox / M365 / local
     * folder) exposes no contact list, so this is a clean `created=0`
     * there, not an error.
     */
    @PostMapping("/connectors/{sourceType}/provision-clients")
    fun provisionClients(
        @PathVariable sourceType: String,
        request: HttpServletRequest
    ): Map<String, Any?> = withActingContext(request) {
        if (!approvedInContext(request)) throw ConnectorAccessDenied("Firm verification required before capture")
        val created = providerSupport.provisionClientFiles(
            tenantId = UUID.fromString(actingTenant(request)),
            firmId = UUID.fromString(actingFirm(request)),
            sourceType = sourceType
        )
        mapOf("sourceType" to sourceType, "clientsCreated" to created)
    }

    /**
     * §6.4 "connector events in a standard schema" (the Xero invoice-
     * status minimum): poll the source's events since [since] and land the
     * new ones in `tenant_common.connector_provider_events`, de-duplicated
     * by (firm, event_key) — a re-poll that re-sees the same events
     * records `newEvents=0`, not a duplicate row.
     */
    @PostMapping("/connectors/{sourceType}/poll-events")
    fun pollEvents(
        @PathVariable sourceType: String,
        @RequestBody body: PollEventsRequest,
        request: HttpServletRequest
    ): Map<String, Any?> = withActingContext(request) {
        if (!approvedInContext(request)) throw ConnectorAccessDenied("Firm verification required before capture")
        val since = body.since?.let { Instant.ofEpochMilli(it) } ?: Instant.EPOCH
        val newEvents = providerSupport.recordEvents(
            tenantId = UUID.fromString(actingTenant(request)),
            firmId = UUID.fromString(actingFirm(request)),
            sourceType = sourceType,
            since = since
        )
        mapOf("sourceType" to sourceType, "newEvents" to newEvents)
    }

    /**
     * Stage + enqueue + drive one uploaded ZIP (F5 §6.8): the archive is
     * walked into the durable per-item queue, each item checksum-verified,
     * content-hash de-duplicated, and handed to the capture pipeline; the
     * response carries the run's reconciliation report. Resumable: a
     * crashed import re-drives from the queue (its `claimed_at` stamps +
     * the drain runner), the de-dup key is the content hash so a re-run
     * never stores a file twice.
     */
    // Content-addressed chunks are private to one admin and destination.
    // Retain interrupted uploads for 24 hours. The final manifest fixes byte order.
    // [clientFileId] is optional (the matching-driven lane, V7): a null
    // destination keys the chunk under the firm's "inbox" segment, the same
    // convention the storage-key builder uses for unassigned items.
    data class Manifest(val clientFileId: UUID? = null, val hashes: List<String>, val sourceName: String? = null)
    private val chunkRoot get() = java.io.File(properties.bulk.stagingDir, "upload-parts")
    /** The chunk owner path: one segment per (tenant, firm, user,
     *  destination). The destination segment is the client-file UUID
     *  string, or the literal "inbox" for a matching-driven (no-destination)
     *  upload — kept as the raw string so the part/missing/finish endpoints
     *  all derive the SAME key from the manifest's clientFileId value. */
    private fun chunk(request: HttpServletRequest, client: UUID?, hash: String): java.io.File {
        require(hash.matches(Regex("[a-f0-9]{64}")))
        val owner = listOf(
            UUID.fromString(actingTenant(request)).toString(),
            UUID.fromString(actingFirm(request)).toString(),
            UUID.fromString(actingUser(request)).toString(),
            client?.toString() ?: "inbox"
        ).joinToString("/")
        return java.io.File(chunkRoot, "$owner/$hash.part")
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3600000)
    fun expireChunks() {
        val cutoff = System.currentTimeMillis() - 86400000L
        chunkRoot.walkBottomUp().filter { it.isFile && it.lastModified() < cutoff }.forEach { it.delete() }
    }

    private fun parts(m: Manifest, request: HttpServletRequest): List<java.io.File> {
        requireApproval(request)
        require(m.hashes.size in 1..64)
        return m.hashes.map { chunk(request, m.clientFileId, it) }
    }

    @PostMapping("/bulk-imports/missing")
    fun missing(@RequestBody m: Manifest, request: HttpServletRequest) =
        parts(m, request).mapIndexedNotNull { i, file -> if (file.isFile) null else i }

    @PostMapping("/bulk-imports/part", consumes = ["multipart/form-data"])
    fun uploadPart(@RequestParam("file") file: MultipartFile, @RequestParam("hash") hash: String,
                   @RequestParam(value = "clientFileId", required = false) client: String?, request: HttpServletRequest): Map<String, Boolean> {
        requireApproval(request)
        // The destination is optional (V7 matching-driven lane). Absent / "inbox"
        // both mean no client-file destination — the chunk is keyed under the
        // firm's inbox segment. A present value must be a valid UUID so the
        // downstream `client_file_id` guard can validate it live.
        val destination = if (client.isNullOrBlank() || client == "inbox") null
            else UUID.fromString(client)
        val target = chunk(request, destination, hash)
        require(file.size in 1L..8388608L)
        val bytes = file.bytes
        require(digest(bytes) == hash) { "CHECKSUM_MISMATCH: upload part. Retry upload." }
        target.parentFile.mkdirs()
        val temp = java.io.File.createTempFile("chunk", ".tmp", target.parentFile)
        try {
            temp.writeBytes(bytes)
            java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
        return mapOf("verified" to true)
    }

    private fun digest(bytes: ByteArray) = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

    @PostMapping("/bulk-imports/finish")
    fun finish(@RequestBody m: Manifest, request: HttpServletRequest): Map<String, Any?> {
        val files = parts(m, request)
        val tenant = UUID.fromString(actingTenant(request))
        val firm = UUID.fromString(actingFirm(request))
        val dir = java.io.File(properties.bulk.stagingDir, "$tenant/$firm").apply { mkdirs() }
        val zip = java.io.File(dir, "${UUID.randomUUID()}.zip")
        try {
            zip.outputStream().use { output ->
                files.forEachIndexed { index, file ->
                    require(file.isFile) { "Missing part ${index + 1}. Resume upload." }
                    val bytes = file.readBytes()
                    if (digest(bytes) != m.hashes[index]) {
                        file.delete()
                        throw IllegalArgumentException("CHECKSUM_MISMATCH: part ${index + 1}. Resume upload.")
                    }
                    output.write(bytes)
                }
            }
            require(zip.length() <= properties.bulk.maxZipBytes)
            java.util.zip.ZipFile(zip).use { require(it.size() > 0) { "Empty archive" } }
        } catch (e: Exception) {
            zip.delete()
            if (e is java.util.zip.ZipException) throw IllegalArgumentException("Invalid ZIP archive")
            throw e
        }
        val out = bulk.importStaged(tenant, firm, m.clientFileId, m.sourceName, zip, actingUser(request))
        files.forEach { it.delete() }
        return mapOf("importId" to out.report["importId"], "report" to out.report, "newDocuments" to out.newDocuments)
    }

    /**
     * [clientFileId] is OPTIONAL (§6.8 V7, the matching-driven lane): when
     * present the run is the manual/exception lane (every captured item
     * lands in that client file, validated live); when absent the run is
     * matching-driven (items captured unassigned into the firm's general
     * inbox, the pipeline's matching + confidence evaluation files each
     * document). Same two-lane contract the backfill endpoint uses.
     */
    @PostMapping("/bulk-imports", consumes = ["multipart/form-data"])
    fun importZip(
        @RequestParam("file") file: MultipartFile,
        @RequestParam(value = "clientFileId", required = false) clientFileId: String?,
        @RequestParam(value = "sourceName", required = false) sourceName: String?,
        request: HttpServletRequest
    ): Map<String, Any?> {
        requireApproval(request)
        require(!file.isEmpty) { "empty ZIP upload" }
        val out = bulk.importZip(
            tenantId = UUID.fromString(actingTenant(request)),
            firmId = UUID.fromString(actingFirm(request)),
            clientFileId = clientFileId?.let { UUID.fromString(it) },
            sourceName = sourceName ?: file.originalFilename,
            zipBytes = file.bytes,
            actorUserId = actingUser(request)
        )
        return mapOf("importId" to out.report["importId"], "report" to out.report, "newDocuments" to out.newDocuments)
    }

    @PostMapping("/bulk-imports/{runId}/resume")
    fun resume(@PathVariable runId: String, request: HttpServletRequest): Map<String, Any?> {
        requireApproval(request)
        val out = bulk.resume(
            tenantId = UUID.fromString(actingTenant(request)),
            firmId = UUID.fromString(actingFirm(request)),
            runId = UUID.fromString(runId),
            actorUserId = actingUser(request)
        )
        return mapOf("importId" to out.report["importId"], "report" to out.report, "newDocuments" to out.newDocuments)
    }

    @GetMapping("/bulk-imports/{runId}")
    fun report(@PathVariable runId: String, request: HttpServletRequest): Map<String, Any?> =
        bulk.report(
            tenantId = UUID.fromString(actingTenant(request)),
            firmId = UUID.fromString(actingFirm(request)),
            runId = UUID.fromString(runId),
            actorUserId = actingUser(request)
        )

    // ── request bodies ───────────────────────────────────────────────────

    data class ConnectRequest(
        val sourceType: String,
        val sourceName: String? = null,
        val scope: Map<String, Any?>? = null,
        val credential: String? = null
    )

    /**
     * `clientFileId` is OPTIONAL (V7, matching-driven backfill): when absent
     * the imported items are captured unassigned (general inbox) and the
     * capture pipeline's matching + confidence evaluation files each
     * document independently (high-confidence auto-file, the rest to the
     * review queue). When present it is the manual/exception destination
     * (the pre-V7 behaviour, unchanged). An optional String parses to null
     * when the key is absent or empty — the payload shape is backward
     * compatible (old clients that send it keep the destination lane).
     */
    data class BackfillRequest(
        val clientFileId: String? = null,
        val folders: Set<String>? = null,
        val automatic: Boolean? = null
    )

    /** The §6.4 event-poll's optional `since` bound (epoch millis; a
     *  null / omitted value is the full history — `Instant.EPOCH`). */
    data class PollEventsRequest(
        val since: Long? = null
    )

    // ── context: ONLY from the verified JWT attributes (never X-* headers) ─
    //
    // The bulk endpoints do NOT need a TenantContext: their service-layer
    // operations already bind it per call (BulkImportService.withTenant).
    // Only the registry endpoints — whose ConnectorService reads
    // TenantContext directly — bind it here for the call.

    private inline fun <T> withActingContext(request: HttpServletRequest, block: () -> T): T {
        TenantContext.set(actingTenant(request), actingFirm(request))
        return try {
            block()
        } finally {
            TenantContext.clear()
        }
    }

    private fun actingTenant(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.tenant") as? String) {
            "Missing authenticated tenant context — a valid Bearer token is required"
        }

    private fun actingFirm(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.firm") as? String) {
            "Missing authenticated firm context — a valid Bearer token is required"
        }

    private fun actingUser(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.user") as? String) {
            "Missing authenticated user context — a valid Bearer token is required"
        }
}
