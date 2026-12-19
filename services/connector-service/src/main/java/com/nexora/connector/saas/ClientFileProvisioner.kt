package com.nexora.connector.saas

import com.nexora.connector.spi.SourceConnector
import com.nexora.connector.store.UuidBinds
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The §6.6 backfill order: "Client files are created for every contact in
 * the connected Xero BEFORE document backfill begins; Drive/Dropbox/mailbox
 * sources map into these files by matching."
 *
 * This is the client-file-creation HALF of that step (the "clients created"
 * number the backfill summary reports, PRD §5.5(d)). It is source-agnostic:
 * it walks the connected source's [SourceConnector.fetchContacts] and
 * creates a `client_parties` + `client_files` pair for every contact that
 * has no client record yet. It is NOT the "mapping into these files by
 * matching" half — that is the §7.1 classification step, which this slice
 * explicitly does not implement; the created files are the destinations the
 * downstream classifier routes documents into.
 *
 * Idempotency (a backfill run twice must not create duplicate parties /
 * files per contact) is the [V4] `connector_client_file_links` de-dup key:
 * one link row per (firm, source_type, source contact key). §7.2's "never
 * organise by source system" is about the document VIEW; this link row is
 * internal bookkeeping that keeps the provision step re-runnable — it does
 * not add a source column to the taxonomy table.
 */
@Component
class ClientFileProvisioner(private val jdbc: NamedParameterJdbcTemplate) {
    private val log = LoggerFactory.getLogger(ClientFileProvisioner::class.java)

    /** The provision outcome (the backfill summary's "clients created"
     *  half): how many client files were created vs already-present. */
    data class ProvisionResult(val created: Int, val matched: Int)

    /**
     * Walk [connector]'s contact list and create a client party + file for
     * each contact that has no client record yet. Runs under the caller's
     * tenant context. [sourceType] is the de-dup key's scope (one source's
     * contacts are distinct from another's even for the same email).
     * Returns the created/matched counts.
     */
    fun provision(
        tenantId: UUID,
        firmId: UUID,
        sourceType: String,
        connector: SourceConnector,
        scope: SourceConnector.Scope
    ): ProvisionResult {
        val created = java.util.concurrent.atomic.AtomicInteger(0)
        val matched = java.util.concurrent.atomic.AtomicInteger(0)
        var cursor: String? = null
        do {
            val page = connector.fetchContacts(scope, cursor)
            page.items.filter { it.kind == SourceConnector.SourceItem.Kind.CONTACT }
                .filter { it.sourceRecordId.isNotBlank() }
                .forEach { contact ->
                    val link = findLink(firmId, sourceType, contact.sourceRecordId)
                    if (link != null) {
                        matched.incrementAndGet()
                    } else {
                        createPartyAndFile(tenantId, firmId, sourceType, contact)
                        created.incrementAndGet()
                    }
                }
            cursor = page.nextCursor
        } while (cursor != null)

        return ProvisionResult(created = created.get(), matched = matched.get())
    }

    /** The de-dup key: an existing link row for this (firm, source, contact)
     *  is the party/file it created, or null when this contact is new. */
    private fun findLink(firmId: UUID, sourceType: String, sourceKey: String): UUID? =
        jdbc.query(
            """
            SELECT client_party_id FROM tenant_common.connector_client_file_links
            WHERE firm_id = :firm AND source_type = :type AND source_key = :key
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("firm", firmId)
                .addValue("type", sourceType)
                .addValue("key", sourceKey),
        ) { rs, _ -> UuidBinds.read(rs, "client_party_id") }
            .firstOrNull()

    private fun createPartyAndFile(tenantId: UUID, firmId: UUID, sourceType: String, contact: SourceConnector.SourceItem) {
        val partyId = UUID.randomUUID()
        val email = contact.detail["email"]?.toString()
        val partyType = (contact.detail["type"]?.toString() ?: "COMPANY")
            .uppercase()
            .takeIf { it == "INDIVIDUAL" || it == "COMPANY" }
            ?: "COMPANY"
        jdbc.update(
            """
            INSERT INTO tenant_common.client_parties
              (id, tenant_id, firm_id, name, type, email, status)
            VALUES (:id, :tid, :fid, :name, :type, :email, 'ACTIVE')
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", partyId)
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("name", contact.name.take(255))
                .addValue("type", partyType)
                .addValue("email", email?.take(255)),
        )

        val fileId = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO tenant_common.client_files
              (id, tenant_id, firm_id, client_id, name, status)
            VALUES (:id, :tid, :fid, :client, :name, 'ACTIVE')
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", fileId)
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("client", partyId)
                .addValue("name", contact.name.take(500)),
        )

        jdbc.update(
            """
            INSERT INTO tenant_common.connector_client_file_links
              (id, tenant_id, firm_id, source_type, source_key, client_party_id, client_file_id)
            VALUES (:id, :tid, :fid, :type, :key, :party, :file)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("tid", tenantId)
                .addValue("fid", firmId)
                .addValue("type", sourceType)
                .addValue("key", contact.sourceRecordId.take(255))
                .addValue("party", partyId)
                .addValue("file", fileId),
        )
        log.info("provisioner: firm $firmId created client party+file for $sourceType contact {}", contact.sourceRecordId)
    }
}
