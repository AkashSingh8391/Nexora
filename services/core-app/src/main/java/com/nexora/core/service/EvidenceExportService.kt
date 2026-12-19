package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.api.RequestContexts
import com.nexora.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.*

@Service
class EvidenceExportService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val auditRecorder: AuditRecorder,
    private val objectMapper: com.fasterxml.jackson.databind.ObjectMapper = jacksonObjectMapper()
) {

    companion object {
        private val TS_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    }

    data class EvidencePack(
        val exportId: String,
        val generatedAt: String,
        val tenantId: String,
        val firmId: String,
        val period: Map<String, String?>,
        val auditChain: AuditChainSummary,
        val files: List<FileEvidence>,
        val integrity: Map<String, Any?>
    )

    data class AuditChainSummary(
        val totalEvents: Int,
        val chainOk: Boolean,
        val brokenAtSeq: Long?
    )

    data class FileEvidence(
        val id: String,
        val name: String,
        val sha256: String,
        val sizeBytes: Long?,
        val uploadedAt: String,
        val version: Int
    )

    @Transactional(readOnly = true)
    fun generateEvidencePack(clientId: String?, periodStart: String?, periodEnd: String?, category: String?): EvidencePack {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val exportId = UUID.randomUUID().toString()
        val generatedAt = Instant.now().toString()

        // 1. Audit chain summary (verifies integrity at export time)
        val chainRaw = auditRecorder.verifyChain()
        val chainSummary = AuditChainSummary(
            totalEvents = (chainRaw["events"] as? Number)?.toInt() ?: 0,
            chainOk = chainRaw["ok"] as? Boolean ?: false,
            brokenAtSeq = (chainRaw["brokenAtSeq"] as? Number)?.toLong()
        )

        // 2. File evidence from the shared tenant_common.files table
        val params = mutableMapOf<String, Any>("tenantId" to tenantId, "firmId" to firmId)
        var sql = """
            SELECT id, filename, original_name, sha256, size_bytes, uploaded_at, version
            FROM tenant_common.files
            WHERE tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL
        """.trimIndent()

        val conditions = mutableListOf<String>()
        if (!clientId.isNullOrBlank()) {
            // §8: filter the firm's files down to one CLIENT's documents.
            // `files.client_file_id` points at `client_files.id` whose
            // `client_id` FK references the (V21-migrated) `clients` table;
            // the legacy `client_parties` reference is removed — V21 moved
            // all live rows into `clients` under the same ids and rewired
            // the FK, so `client_files` + `clients` is the exact gate.
            // (client_parties is no longer consulted anywhere in the app.)
            conditions.add(
                "client_file_id IN (SELECT cf.id FROM tenant_common.client_files cf" +
                    " WHERE cf.client_id = :clientId::uuid AND cf.firm_id = :firmId AND cf.deleted_at IS NULL)"
            )
            params["clientId"] = clientId
        }
        if (!periodStart.isNullOrBlank()) {
            conditions.add("uploaded_at >= :periodStart::timestamptz")
            params["periodStart"] = periodStart
        }
        if (!periodEnd.isNullOrBlank()) {
            conditions.add("uploaded_at <= :periodEnd::timestamptz")
            params["periodEnd"] = periodEnd
        }
        if (!category.isNullOrBlank()) {
            conditions.add("classification = :category")
            params["category"] = category
        }
        if (conditions.isNotEmpty()) {
            sql += " AND " + conditions.joinToString(" AND ")
        }
        sql += " ORDER BY uploaded_at DESC LIMIT 500"

        val files = jdbc.query(sql, params) { rs, _ ->
            FileEvidence(
                id = rs.getString("id"),
                name = rs.getString("original_name"),
                sha256 = rs.getString("sha256") ?: "",
                sizeBytes = rs.getObject("size_bytes")?.let { (it as Number).toLong() },
                uploadedAt = rs.getTimestamp("uploaded_at")?.toInstant()?.toString() ?: "",
                version = rs.getInt("version")
            )
        }

        // 3. Record the export in the audit chain
        val actor = RequestContexts.actingUserId()
        auditRecorder.record(
            action = AuditRecorder.Actions.EVIDENCE_EXPORTED,
            resourceType = "evidence_pack",
            details = mapOf(
                "export_id" to exportId,
                "client_id" to (clientId ?: ""),
                "category" to (category ?: ""),
                "file_count" to files.size
            ),
            actorUserId = actor,
            resourceId = exportId
        )

        val integrity = mapOf(
            "chainOk" to chainSummary.chainOk,
            "brokenAtSeq" to chainSummary.brokenAtSeq,
            "fileCount" to files.size,
            "filesHashed" to files.all { it.sha256.isNotBlank() },
            "exportId" to exportId
        )

        return EvidencePack(
            exportId = exportId,
            generatedAt = generatedAt,
            tenantId = tenantId.toString(),
            firmId = firmId.toString(),
            period = mapOf(
                "start" to periodStart,
                "end" to periodEnd
            ),
            auditChain = chainSummary,
            files = files,
            integrity = integrity
        )
    }
}
