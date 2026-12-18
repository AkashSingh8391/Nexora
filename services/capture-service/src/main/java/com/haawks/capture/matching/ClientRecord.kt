package com.haawks.capture.matching

/**
 * A read-only view of one `tenant_common.clients` row (V21 shape) — what the
 * matcher may compare extracted entities against.
 *
 * `registrationNumber` / `clientReference` have NO dedicated columns in
 * `clients`; when a firm records them they live in the `metadata` JSONB
 * (`registration_number` / `client_reference`, camel-case aliases accepted).
 * Both are `null` when absent — the matcher's layers then simply skip them
 * (no invented values, §4/§6).
 */
data class ClientRecord(
    val id: String,
    val name: String,
    val clientType: String?,
    val postcode: String?,
    val emails: List<String>,
    val registrationNumber: String?,
    val clientReference: String?,
    val phone: String? = null
)

/**
 * Where matching candidate clients come from. The only implementation reads
 * `tenant_common.clients` scoped to the acting tenant + firm (fail-closed);
 * there is deliberately NO path that returns clients across firms/tenants
 * (§3 "Do not match clients across different firms or tenants").
 */
interface ClientRecordRepository {

    /**
     * All live (non-deleted) clients of the acting tenant within [firmId].
     * Requires [com.haawks.shared.tenant.TenantContext] bound to the acting
     * tenant; on PostgreSQL RLS is the independent second layer, so a bug
     * that forgets the WHERE clause returns zero rows (fail-closed).
     */
    fun clientsForFirm(firmId: String): List<ClientRecord>

    /**
     * The client that OWNS a client file: `client_files.client_id`, scoped to
     * (acting tenant, [firmId]). `null` when the file is absent or belongs
     * to another firm/tenant. This is the strongest ownership anchor: a
     * document captured inside a client's file was filed there on purpose.
     */
    fun owningClientOfClientFile(clientFileId: String, firmId: String): ClientRecord?

    /**
     * Look up one live client by id, scoped to (acting tenant, [firmId]) —
     * the review-queue "assign the correct existing client" validation
     * (§5.5): an assignment to a client that does not exist in this firm
     * (or that was deleted) is rejected. READ-ONLY: this repository never
     * writes to `clients`.
     */
    fun findClient(clientId: String, firmId: String): ClientRecord?
}
