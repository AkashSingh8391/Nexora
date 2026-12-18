package com.haawks.connector.bulk

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.connector.config.ConnectorProperties
import com.haawks.connector.store.ConnectionStore
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Single connector instance. Keep consent and checkpoints in its private staging volume. */
@Service
class AutomaticCapture(
    properties: ConnectorProperties,
    private val jdbc: NamedParameterJdbcTemplate,
    private val connections: ConnectionStore,
    private val bulk: BulkImportService
) {
    private val localFirm = System.getenv("HAAWKS_CAPTURE_FIRM_ID")?.let(UUID::fromString)
    private val localTenant = System.getenv("HAAWKS_CAPTURE_TENANT_ID")?.let(UUID::fromString)
    fun eligible(tenant: UUID, firm: UUID) = (localFirm == null && localTenant == null) ||
        (localFirm == firm && localTenant == tenant)

    private val directory = File(properties.bulk.stagingDir, "subscriptions")
    private val mapper = jacksonObjectMapper()
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    data class Watch(
        val tenant: UUID, val firm: UUID, val source: String,
        /** NULL for matching-driven watches (V7): each tick's backfill
         *  captures unassigned and the pipeline's matching + confidence
         *  evaluation files each document; a legacy watch JSON carries a
         *  destination and keeps the manual lane. */
        val destination: UUID? = null,
        val actor: String, val folders: Set<String>, val checkpoint: MutableSet<String>,
        val lastRun: String?, val failed: Boolean = false
    )

    private fun path(tenant: UUID, firm: UUID, source: String): File {
        require(source.matches(Regex("[a-z0-9_]+")))
        return File(directory, "$tenant-$firm-$source.json")
    }

    private fun save(w: Watch) {
        val file = path(w.tenant, w.firm, w.source)
        directory.mkdirs()
        val temp = Files.createTempFile(directory.toPath(), "capture", ".tmp")
        try {
            mapper.writeValue(temp.toFile(), w)
            Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temp) }
    }

    fun status(tenant: UUID, firm: UUID, source: String): Map<String, Any?>? {
        val file = path(tenant, firm, source)
        if (!file.exists()) return null
        val w = mapper.readValue(file, Watch::class.java)
        return mapOf("clientFileId" to w.destination, "folders" to w.folders,
            "lastRun" to w.lastRun, "failed" to w.failed)
    }

    @Synchronized
    fun stop(tenant: UUID, firm: UUID, source: String) {
        Files.deleteIfExists(path(tenant, firm, source).toPath())
    }

    @Synchronized
    fun start(tenant: UUID, firm: UUID, source: String, destination: UUID?, actor: String,
              folders: Set<String>, checkpoint: MutableSet<String>, run: String?) {
        require(folders.isNotEmpty())
        save(Watch(tenant, firm, source, destination, actor, folders, checkpoint, run))
    }

    @Scheduled(fixedDelayString = "\${CONNECTOR_CAPTURE_INTERVAL_MS:60000}", initialDelay = 30000)
    fun tick() {
        directory.listFiles { file -> file.extension == "json" }?.forEach { file ->
            try { runWatch(file) } catch (e: Exception) {
                log.warn("Automatic capture failed: {}", e.javaClass.simpleName)
            }
        }
    }

    @Synchronized
    private fun runWatch(file: File) {
        if (!file.exists()) return
        val w = mapper.readValue(file, Watch::class.java)
        if (!eligible(w.tenant, w.firm)) return
        require(file == path(w.tenant, w.firm, w.source))
        try {
            TenantContext.set(w.tenant.toString(), w.firm.toString())
            val approved = jdbc.queryForObject(
                "SELECT count(*) FROM tenant_common.firms WHERE tenant_id=:t AND id=:f AND verification_status='APPROVED'",
                mapOf("t" to w.tenant, "f" to w.firm), Long::class.java) == 1L
            if (!approved || connections.get(w.firm, w.source)?.status != "CONNECTED") return
            val out = bulk.backfill(w.tenant, w.firm, w.source, w.destination, w.actor, w.folders, w.checkpoint)
            val failed = (out.report["failed"] as? Number)?.toInt()?.let { it > 0 } ?: false
            if (!failed) {
                TenantContext.set(w.tenant.toString(), w.firm.toString())
                connections.recordSync(w.firm, w.source)
            }
            save(w.copy(lastRun = out.report["importId"]?.toString() ?: w.lastRun, failed = failed))
        } catch (e: Exception) {
            save(w.copy(failed = true))
            throw e
        } finally { TenantContext.clear() }
    }
}
