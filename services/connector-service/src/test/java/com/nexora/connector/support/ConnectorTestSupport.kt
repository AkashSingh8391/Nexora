package com.nexora.connector.support

import com.nexora.shared.audit.AuditHashing
import org.springframework.jdbc.core.JdbcTemplate
import java.security.MessageDigest

/**
 * Per-test H2 hygiene + shared assertions for the connector slice.
 *
 * The in-memory H2 (`connector_service_test`, `DB_CLOSE_DELAY=-1`) is
 * shared across every @SpringBootTest class in the module JVM
 * (capture-service uses the same convention), so residue from one test
 * would otherwise be read by the next. [clean] wipes the tables this
 * slice touches; the H2 mirror has no FK constraints, so the order is
 * free — it is listed parent-first for readability. It deletes ONLY
 * this module's rows — it never touches any other service's fixtures or
 * production data (the standing test-safety rule).
 */
object ConnectorTestSupport {

    fun clean(jdbc: JdbcTemplate) {
        jdbc.update("DELETE FROM tenant_common.bulk_import_items")
        jdbc.update("DELETE FROM tenant_common.bulk_imports")
        jdbc.update("DELETE FROM tenant_common.file_versions")
        jdbc.update("DELETE FROM tenant_common.files")
        jdbc.update("DELETE FROM tenant_common.document_captures")
        jdbc.update("DELETE FROM tenant_common.document_filing")
        jdbc.update("DELETE FROM tenant_common.document_review_queue")
        jdbc.update("DELETE FROM tenant_common.outbox_events")
        jdbc.update("DELETE FROM tenant_common.client_files")
        jdbc.update("DELETE FROM tenant_common.client_parties")
        jdbc.update("DELETE FROM tenant_common.connector_provider_events")
        jdbc.update("DELETE FROM tenant_common.connector_client_file_links")
        jdbc.update("DELETE FROM tenant_common.audit_events")
        jdbc.update("DELETE FROM public.connector_connections")
    }

    /** Seed a live matter client file — the bulk-import destination
     *  [com.nexora.connector.handoff.CaptureHandoff.clientFileExists]
     *  reads exactly this row. */
    fun seedClientFile(jdbc: JdbcTemplate, tenantId: String, firmId: String, clientFileId: String) {
        jdbc.update(
            "INSERT INTO tenant_common.client_files (id, tenant_id, firm_id, client_id, name, status) " +
                "VALUES (?, ?, ?, ?, 'Matter file', 'ACTIVE')",
            clientFileId, tenantId, firmId, ConnectorTestData.CLIENT,
        )
    }

    /** Seed a live `files` row with a given sha256 — the content-hash
     *  de-duplication probe [com.nexora.connector.handoff.
     *  CaptureHandoff.firmHasSha256] reads it. */
    fun seedFileWithSha256(jdbc: JdbcTemplate, tenantId: String, firmId: String, documentId: String, sha256: String) {
        jdbc.update(
            "INSERT INTO tenant_common.files " +
                "(id, tenant_id, firm_id, client_file_id, filename, size_bytes, sha256, storage_key, version, is_latest) " +
                "VALUES (?, ?, ?, ?, 'seed.pdf', 100, ?, 'seed-storage-key', 1, TRUE)",
            documentId, tenantId, firmId, ConnectorTestData.CLIENT_FILE, sha256,
        )
    }

    /**
     * Verify the shared audit chain for one tenant: chain_seq contiguous
     * from 1, every previous_hash pointing at the predecessor's
     * event_hash (GENESIS for the head), and every event_hash matching
     * a recomputed [AuditHashing.eventHash] over the STORED bytes
     * (details round-trips verbatim because the H2 mirror is TEXT, the
     * same guarantee as the production JSONB→TEXT V5/V6 re-seal).
     * Returns the row count (>= 1 proves the chain was sealed).
     */
    fun verifyAuditChain(jdbc: JdbcTemplate, tenantId: String): Int {
        val rows = jdbc.queryForList(
            "SELECT chain_seq, action, resource_type, resource_id, actor_user_id, actor_type, " +
                "details, previous_hash, event_hash, occurred_at " +
                "FROM tenant_common.audit_events " +
                "WHERE tenant_id = ? AND chain_seq IS NOT NULL ORDER BY chain_seq",
            tenantId
        )
        var prevHash = AuditHashing.GENESIS
        var expectedSeq = 1L
        for (r in rows) {
            val seq = (r["chain_seq"] as Number).toLong()
            require(seq == expectedSeq) { "audit chain gap for $tenantId: expected seq $expectedSeq, found $seq" }
            val details = r["details"].toString()
            val recomputed = AuditHashing.eventHash(
                previousHash = prevHash,
                chainSeq = seq,
                action = r["action"].toString(),
                resourceType = r["resource_type"].toString(),
                resourceId = r["resource_id"]?.toString(),
                actorUserId = r["actor_user_id"]?.toString(),
                actorType = r["actor_type"].toString(),
                details = details,
                occurredEpochSec = (r["occurred_at"] as java.sql.Timestamp).toInstant().epochSecond,
            )
            require(recomputed == r["event_hash"]) { "audit event_hash mismatch at seq $seq for $tenantId" }
            require(r["previous_hash"].toString() == prevHash) {
                "audit previous_hash mismatch at seq $seq for $tenantId"
            }
            prevHash = recomputed
            expectedSeq++
        }
        return rows.size
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** COUNT(*) via queryForMap — Spring 7 removed [JdbcTemplate.queryForInt]
     *  (the same idiom as capture-service's ReviewStaffApiTest.auditCount).
     *  A bare COUNT(*) always returns exactly one row. */
    fun count(jdbc: JdbcTemplate, sql: String, vararg args: Any?): Int {
        val row = jdbc.queryForMap(sql, *args)
        return (row.values.first() as Number).toInt()
    }
}
