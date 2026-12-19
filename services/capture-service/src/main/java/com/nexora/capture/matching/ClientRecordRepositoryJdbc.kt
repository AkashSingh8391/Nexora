package com.nexora.capture.matching

import com.fasterxml.jackson.databind.ObjectMapper
import com.nexora.capture.store.UuidBinds
import com.nexora.shared.tenant.TenantContext
import org.springframework.dao.EmptyResultDataAccessException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service

/**
 * [ClientRecordRepository] over `tenant_common.clients` (V21) + the
 * `client_files` ownership join — the ONLY place matching touches client
 * data. Reads are:
 *  - scoped to the acting [TenantContext] tenant AND [firmId] in the WHERE
 *    clause (application layer), and
 *  - on PostgreSQL additionally gated by RLS (V21's `client_tenant_isolation`
 *    policy, ENABLE+FORCE, keyed on the `app.current_tenant` GUC) — a
 *    bug that forgets the WHERE clause returns ZERO rows, never another
 *    tenant's clients (fail-closed). There is no method that can return
 *    cross-firm / cross-tenant clients (§3).
 *
 * Client registration / reference numbers have no dedicated column; when a
 * firm records them they live in `clients.metadata` JSONB
 * (`registration_number` / `client_reference`). Both are surfaced onto
 * [ClientRecord] (null when absent — the matcher layers skip them, no
 * invented values).
 *
 * Portability: `emails` is `TEXT[]` in Postgres (read via `getString` as a
 * `'a@b.co','c@d.co'` literal) and plain TEXT in the H2 test schema, which
 * stores that SAME literal form — [parseEmails] handles both identically.
 * The phone column is read directly, and `metadata` is JSONB (Postgres) /
 * TEXT (H2), read via `getString` + Jackson.
 */
@Service
class ClientRecordRepositoryJdbc(
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper
) : ClientRecordRepository {

    private val clientMapper: RowMapper<ClientRecord> = RowMapper { rs, _ ->
        val meta = runCatching {
            val node = objectMapper.readTree(rs.getString("metadata"))
            node?.let {
                registrationOrRef(it, "registration_number", "registrationNumber") to
                    registrationOrRef(it, "client_reference", "clientReference")
            }
        }.getOrNull()
        ClientRecord(
            id = rs.getString("id"),
            name = rs.getString("name"),
            clientType = rs.getString("client_type"),
            postcode = rs.getString("postcode"),
            emails = parseEmails(rs.getString("emails")),
            registrationNumber = meta?.first,
            clientReference = meta?.second,
            phone = rs.getString("phone")
        )
    }

    override fun clientsForFirm(firmId: String): List<ClientRecord> {
        val tenant = requireTenant()
        return jdbc.query(
            "SELECT id, name, client_type, postcode, emails, phone, metadata " +
                "FROM tenant_common.clients " +
                "WHERE tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL " +
                "ORDER BY name",
            MapSqlParameterSource().addValue("tenantId", UuidBinds.bind(tenant)).addValue("firmId", UuidBinds.bind(firmId)),
            clientMapper
        )
    }

    override fun owningClientOfClientFile(clientFileId: String, firmId: String): ClientRecord? {
        val tenant = requireTenant()
        val row = try {
            jdbc.queryForMap(
                "SELECT c.id, c.name, c.client_type, c.postcode, c.emails, c.phone, c.metadata " +
                    "FROM tenant_common.client_files cf " +
                    "JOIN tenant_common.clients c ON c.id = cf.client_id " +
                    "WHERE cf.id = :clientFileId AND cf.firm_id = :firmId " +
                    "  AND cf.tenant_id = :tenantId AND cf.deleted_at IS NULL " +
                    "  AND c.tenant_id = :tenantId AND c.deleted_at IS NULL",
                MapSqlParameterSource()
                    .addValue("tenantId", UuidBinds.bind(tenant))
                    .addValue("firmId", UuidBinds.bind(firmId))
                    .addValue("clientFileId", UuidBinds.bind(clientFileId))
            )
        } catch (_: EmptyResultDataAccessException) {
            return null
        }
        return ClientRecord(
            id = row["id"].toString(),
            name = row["name"].toString(),
            clientType = row["client_type"]?.toString(),
            postcode = row["postcode"]?.toString(),
            emails = parseEmails(row["emails"]?.toString()),
            registrationNumber = registrationOrRefMeta(row["metadata"]?.toString(), "registration_number", "registrationNumber"),
            clientReference = registrationOrRefMeta(row["metadata"]?.toString(), "client_reference", "clientReference"),
            phone = row["phone"]?.toString()
        )
    }

    /**
     * One live client by id, scoped to the acting tenant + [firmId]
     * (`deleted_at IS NULL` — an assignment to a deleted client is rejected,
     * §5.5 "Assigning the correct existing client"). NULL when the client is
     * absent from this firm (or another tenant's — fail-closed).
     */
    override fun findClient(clientId: String, firmId: String): ClientRecord? {
        val tenant = requireTenant()
        val row = try {
            jdbc.queryForMap(
                "SELECT id, name, client_type, postcode, emails, phone, metadata " +
                    "FROM tenant_common.clients " +
                    "WHERE id = :clientId AND tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL",
                MapSqlParameterSource().addValue("clientId", UuidBinds.bind(clientId))
                    .addValue("tenantId", UuidBinds.bind(tenant))
                    .addValue("firmId", UuidBinds.bind(firmId))
            )
        } catch (_: EmptyResultDataAccessException) {
            return null
        }
        return ClientRecord(
            id = row["id"].toString(),
            name = row["name"].toString(),
            clientType = row["client_type"]?.toString(),
            postcode = row["postcode"]?.toString(),
            emails = parseEmails(row["emails"]?.toString()),
            registrationNumber = registrationOrRefMeta(row["metadata"]?.toString(), "registration_number", "registrationNumber"),
            clientReference = registrationOrRefMeta(row["metadata"]?.toString(), "client_reference", "clientReference"),
            phone = row["phone"]?.toString()
        )
    }

    private fun requireTenant(): String {
        val t = TenantContext.tenantId()
        require(t != null && t.isNotBlank()) {
            "ClientRecordRepository: no acting tenant bound — refusing to read a tenant-scoped client table"
        }
        return t
    }

    private fun registrationOrRef(node: com.fasterxml.jackson.databind.JsonNode, lower: String, camel: String): String? =
        if (node.has(lower)) node.get(lower).asText().takeIf { it.isNotBlank() }
        else if (node.has(camel)) node.get(camel).asText().takeIf { it.isNotBlank() }
        else null

    private fun registrationOrRefMeta(raw: String?, lower: String, camel: String): String? {
        val node = raw?.let { runCatching { objectMapper.readTree(it) }.getOrNull() } ?: return null
        return registrationOrRef(node, lower, camel)
    }

    /**
     * Read an `emails` column value as a list. Postgres `TEXT[]` returns a
     * `'a@b','c@d'` literal via `getString`; the H2 mirror stores that same
     * literal form. `{'a','b'}` / `{}` / null are handled; a bare
     * `a@b` (no braces, single) is tolerated too.
     */
    private fun parseEmails(raw: String?): List<String> {
        val s = raw?.trim() ?: return emptyList()
        val body = s.removeSurrounding("{", "}").trim()
        if (body.isEmpty()) return emptyList()
        return body.split(",")
            .map { it.trim().removeSurrounding("'", "").removeSurrounding("\"", "") }
            .filter { it.isNotEmpty() }
    }
}
