package com.haawks.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.core.dto.ClientListRequest
import com.haawks.core.dto.ClientListResponse
import com.haawks.core.dto.ClientResponse
import com.haawks.core.dto.ClientAddressResponse
import com.haawks.core.dto.CreateClientRequest
import com.haawks.core.dto.UpdateClientRequest
import com.haawks.core.dto.PaginationMeta
import com.haawks.core.exception.ConflictException
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class ClientService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val audit: AuditRecorder
) {

    data class CurrentState(
        val name: String,
        val clientType: String,
        val emails: List<String>,
        val phone: String?,
        val addressLine1: String?,
        val city: String?,
        val postcode: String?,
        val country: String?,
        val tenantId: String,
        val firmId: String,
        val createdAt: String?
    )

    private fun tenant(): UUID =
        UUID.fromString(TenantContext.tenantId() ?: throw IllegalStateException("Missing tenant context"))

    private fun requireFirm(): UUID {
        val firmStr = TenantContext.firmId()
            ?: throw IllegalStateException("Missing firm context; cannot create client")
        return UUID.fromString(firmStr)
    }

    private fun actingUserId(): String? {
        val attrs = org.springframework.web.context.request.RequestContextHolder
            .getRequestAttributes()
            as? org.springframework.web.context.request.ServletRequestAttributes
        return attrs?.request?.getAttribute("X-User-ID") as? String
    }

    private fun callerPermissions(): List<String> {
        val attrs = org.springframework.web.context.request.RequestContextHolder
            .getRequestAttributes()
            as? org.springframework.web.context.request.ServletRequestAttributes
        val permsJson = attrs?.request?.getAttribute("X-Role-Permissions") as? String ?: return emptyList()
        return try {
            jacksonObjectMapper().readValue(
                permsJson,
                jacksonObjectMapper().typeFactory.constructCollectionType(List::class.java, String::class.java)
            )
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun canReadAllClients(): Boolean {
        val perms = callerPermissions()
        return perms.contains("*") || perms.contains("clients:read")
    }

    // ── Lifecycle: status / archive / restore (Phase 4) ─────────────────────
    //
    // State model reuses the existing `status` column: ACTIVE, INACTIVE,
    // ARCHIVED. Archiving NEVER deletes the client row or its client files /
    // folders / documents — only `status` and the `metadata.previous_status`
    // marker change, so document retention and any legal hold on the files
    // is untouched by construction.

    private val activeStatuses = setOf("ACTIVE", "INACTIVE")

    /**
     * Load the lifecycle-relevant columns of a client, 404 when it does not
     * exist in THIS tenant + firm (the cross-tenant test case) or the caller
     * cannot access it.
     */
    private fun loadLifecycleRow(clientId: String): Map<String, Any> {
        val tenantId = tenant()
        val firmId = requireFirm()
        val cid = try {
            UUID.fromString(clientId)
        } catch (e: Exception) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Client not found"
            )
        }

        if (!canAccess(cid)) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found or access denied"
            )
        }

        return jdbc.query(
            """
            SELECT name, status,
                   COALESCE(metadata->>'previous_status', '') AS previous_status,
                   updated_at, created_at
            FROM tenant_common.clients
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to cid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            mapOf(
                "name" to rs.getString("name"),
                "status" to rs.getString("status"),
                "previous_status" to (rs.getString("previous_status") ?: ""),
                "updated_at" to (rs.getTimestamp("updated_at")?.toInstant()?.toString() ?: ""),
                "created_at" to (rs.getTimestamp("created_at")?.toInstant()?.toString() ?: "")
            )
        }.firstOrNull()
            ?: throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Client not found"
            )
    }

    private fun lifecycleResponse(clientId: String, current: Map<String, Any>, newStatus: String) =
        com.haawks.core.dto.ClientLifecycleResponse(
            id = clientId,
            name = current["name"] as String,
            status = newStatus,
            archived = newStatus == "ARCHIVED",
            updatedAt = java.time.Instant.now().toString()
        )

    private fun updateStatus(clientId: String, newStatus: String): Map<String, Any> {
        val tenantId = tenant()
        val firmId = requireFirm()
        val cid = UUID.fromString(clientId)
        val rows = jdbc.update(
            """
            UPDATE tenant_common.clients
            SET status = :status, updated_at = NOW()
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("status" to newStatus, "cid" to cid, "tid" to tenantId, "fid" to firmId)
        )
        if (rows == 0) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND, "Client not found"
            )
        }
        return loadLifecycleRow(clientId)
    }

    @Transactional
    fun changeStatus(clientId: String, request: com.haawks.core.dto.ChangeClientStatusRequest): com.haawks.core.dto.ClientLifecycleResponse {
        val current = loadLifecycleRow(clientId)
        val from = (current["status"] as String).uppercase()
        val to = request.status.uppercase()

        if (to !in activeStatuses) {
            throw com.haawks.core.exception.ConflictException(
                "Status '$to' cannot be set via /status; use /archive or /restore for ARCHIVED"
            )
        }
        if (from == "ARCHIVED") {
            throw com.haawks.core.exception.ConflictException(
                "Archived clients cannot be set to $to directly; use /restore"
            )
        }

        val changed = from != to
        if (changed) {
            updateStatus(clientId, to)
            try {
                audit.record(
                    action = AuditRecorder.Actions.CLIENT_STATUS_CHANGED,
                    resourceType = "client",
                    details = mapOf(
                        "client_id" to clientId,
                        "from" to from,
                        "to" to to
                    ),
                    actorUserId = actingUserId(),
                    resourceId = clientId
                )
            } catch (e: Exception) {
                // Audit failure must not break the business request
            }
        }

        return lifecycleResponse(clientId, current, to)
    }

    @Transactional
    fun archive(clientId: String): com.haawks.core.dto.ClientLifecycleResponse {
        val current = loadLifecycleRow(clientId)
        val from = (current["status"] as String).uppercase()
        if (from == "ARCHIVED") {
            throw com.haawks.core.exception.ConflictException("Client is already archived")
        }

        val tenantId = tenant()
        val firmId = requireFirm()
        val cid = UUID.fromString(clientId)
        // Remember the pre-archive status in the existing JSONB metadata so
        // /restore can return the client to exactly where it was.
        jdbc.update(
            """
            UPDATE tenant_common.clients
            SET status = 'ARCHIVED',
                metadata = COALESCE(metadata, '{}'::jsonb) || jsonb_build_object('previous_status', :prev),
                updated_at = NOW()
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("prev" to from, "cid" to cid, "tid" to tenantId, "fid" to firmId)
        )

        val updated = loadLifecycleRow(clientId)
        try {
            audit.record(
                action = AuditRecorder.Actions.CLIENT_ARCHIVED,
                resourceType = "client",
                details = mapOf(
                    "client_id" to clientId,
                    "previous_status" to from
                ),
                actorUserId = actingUserId(),
                resourceId = clientId
            )
        } catch (e: Exception) {
            // Audit failure must not break the business request
        }
        return lifecycleResponse(clientId, updated, "ARCHIVED")
    }

    @Transactional
    fun restore(clientId: String, targetStatus: String? = null): com.haawks.core.dto.ClientLifecycleResponse {
        val current = loadLifecycleRow(clientId)
        val from = (current["status"] as String).uppercase()
        if (from != "ARCHIVED") {
            throw com.haawks.core.exception.ConflictException("Client is not archived")
        }

        // Restored status: explicit target if given, else the remembered
        // pre-archive status (falling back to ACTIVE).
        val previous = (current["previous_status"] as String).uppercase()
        val to = (targetStatus?.uppercase() ?: (if (previous in activeStatuses) previous else "ACTIVE"))
        if (to !in activeStatuses) {
            throw IllegalArgumentException(
                "Restore target must be one of: ACTIVE, INACTIVE"
            )
        }

        val tenantId = tenant()
        val firmId = requireFirm()
        val cid = UUID.fromString(clientId)
        jdbc.update(
            """
            UPDATE tenant_common.clients
            SET status = :status,
                metadata = COALESCE(metadata, '{}'::jsonb) - 'previous_status',
                updated_at = NOW()
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("status" to to, "cid" to cid, "tid" to tenantId, "fid" to firmId)
        )

        val updated = loadLifecycleRow(clientId)
        try {
            audit.record(
                action = AuditRecorder.Actions.CLIENT_RESTORED,
                resourceType = "client",
                details = mapOf(
                    "client_id" to clientId,
                    "from" to from,
                    "to" to to
                ),
                actorUserId = actingUserId(),
                resourceId = clientId
            )
        } catch (e: Exception) {
            // Audit failure must not break the business request
        }
        return lifecycleResponse(clientId, updated, to)
    }

    // ── Create ──────────────────────────────────────────────────────────────

    @Transactional
    fun create(request: CreateClientRequest): ClientResponse {
        val tenantId = tenant()
        val firmId = requireFirm()

        // 1. Validate unique client name within this firm
        val existing = jdbc.query(
            """
            SELECT 1 FROM tenant_common.clients
            WHERE tenant_id = :t AND firm_id = :f
              AND LOWER(name) = LOWER(:name) AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("t" to tenantId, "f" to firmId, "name" to request.name)
        ) { _, _ -> 1 }

        if (existing.isNotEmpty()) {
            throw ConflictException("Client '${request.name}' already exists in this firm")
        }

        // 2. Validate client type enum
        val validTypes = setOf("LIMITED_COMPANY", "SOLE_TRADER", "PARTNERSHIP")
        val clientType = request.clientType.uppercase()
        if (clientType !in validTypes) {
            throw IllegalArgumentException("Invalid client type: ${request.clientType}. Must be one of: $validTypes")
        }

        // 3. Validate email formats
        val emailRegex = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        val invalidEmails = request.emails.filter { !emailRegex.matches(it) }
        if (invalidEmails.isNotEmpty()) {
            throw IllegalArgumentException("Invalid email format: ${invalidEmails.joinToString(", ")}")
        }

        // 3b. Validate postcode format (if provided)
        request.postcode?.let { pc ->
            val postcodeRegex = Regex("^[A-Z0-9 ]{1,20}$")
            if (!postcodeRegex.matches(pc)) {
                throw IllegalArgumentException("Invalid postcode format: $pc")
            }
        }

        // 3c. Validate country format (if provided)
        request.country?.let { c ->
            val countryRegex = Regex("^[A-Z]{2}$")
            if (!countryRegex.matches(c)) {
                throw IllegalArgumentException("Country must be a 2-letter ISO code (e.g. GB): $c")
            }
        }

        // 4. Create client
        val clientId = UUID.randomUUID()
        val objectMapper = jacksonObjectMapper()
        val emailsJson = objectMapper.writeValueAsString(request.emails)

        try {
            jdbc.update(
                """
                INSERT INTO tenant_common.clients
                  (id, tenant_id, firm_id, name, client_type, emails, phone,
                   address_line1, city, postcode, country, notes, status, metadata, created_by)
                VALUES
                  (:id, :tid, :fid, :name, :type, :emails::text[], :phone,
                   :addr1, :city, :postcode, :country, :notes, 'ACTIVE', '{}', :createdBy)
                """.trimIndent(),
                mapOf(
                    "id" to clientId,
                    "tid" to tenantId,
                    "fid" to firmId,
                    "name" to request.name,
                    "type" to clientType,
                    "emails" to request.emails.toTypedArray(),
                    "phone" to request.phone,
                    "addr1" to request.addressLine1,
                    "city" to request.city,
                    "postcode" to request.postcode,
                    "country" to (request.country ?: "GB"),
                    "notes" to request.notes,
                    "createdBy" to actingUserId()?.let { UUID.fromString(it) }
                )
            )
        } catch (e: org.springframework.dao.DataIntegrityViolationException) {
            // A concurrent same-name create won the check-then-insert race:
            // its INSERT passed the pre-check too, and the second one trips
            // the partial unique index idx_clients_firm_name. Surface as a
            // 409, not a 500.
            throw ConflictException("Client '${request.name}' already exists in this firm")
        }

        // 5. Automatically create one associated Client File
        val clientFileId = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO tenant_common.client_files
              (id, tenant_id, firm_id, client_id, matter_ref, name, description, status, classification, tags, created_by)
            VALUES
              (:id, :tid, :fid, :cid, :mr, :n, :d, 'ACTIVE', NULL, '{}', :createdBy)
            """.trimIndent(),
            mapOf(
                "id" to clientFileId,
                "tid" to tenantId,
                "fid" to firmId,
                "cid" to clientId,
                "mr" to "DEFAULT",
                "n" to "Default File - ${request.name}",
                "d" to "Auto-created client file for ${request.name}",
                "createdBy" to actingUserId()?.let { UUID.fromString(it) }
            )
        )

        // 5b. Seed the standard accountancy folder structure under the new
        // client file so the drive has a consistent starting layout. Failures
        // are non-fatal (a client should still be created even if seeding a
        // folder trips a partial-index race) — the folders are conveniences.
        createStandardFolderStructure(clientFileId, tenantId, firmId)

        // 6. Record audit event
        try {
            audit.record(
                action = AuditRecorder.Actions.CLIENT_CREATED,
                resourceType = "client",
                details = mapOf(
                    "client_id" to clientId.toString(),
                    "client_name" to request.name,
                    "client_type" to clientType,
                    "emails" to request.emails
                ),
                actorUserId = actingUserId(),
                resourceId = clientId.toString()
            )
        } catch (e: Exception) {
            // Audit failure must not break the business request
        }

        // 7. Build response
        val now = java.time.Instant.now().toString()
        return ClientResponse(
            id = clientId.toString(),
            name = request.name,
            clientType = clientType,
            emails = request.emails,
            phone = request.phone,
            address = ClientAddressResponse(
                addressLine1 = request.addressLine1,
                city = request.city,
                postcode = request.postcode,
                country = request.country ?: "GB"
            ),
            status = "ACTIVE",
            notes = request.notes,
            clientFileId = clientFileId.toString(),
            createdAt = now,
            updatedAt = now,
            createdBy = actingUserId()
        )
    }

    // ── Update ──────────────────────────────────────────────────────────────

    @Transactional
    fun update(clientId: String, request: UpdateClientRequest): ClientResponse {
        val tenantId = tenant()
        val firmId = requireFirm()
        val cid = UUID.fromString(clientId)

        if (!canAccess(cid)) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found or access denied"
            )
        }

        val current = jdbc.query(
            """
            SELECT name, client_type, emails, phone, address_line1, city, postcode, country,
                   notes, tenant_id, firm_id, created_at
            FROM tenant_common.clients
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to cid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            val emailsList = (rs.getArray("emails")?.array as? Array<String>)?.toList() ?: emptyList<String>()
            mapOf(
                "name" to rs.getString("name"),
                "client_type" to rs.getString("client_type"),
                "emails" to emailsList,
                "phone" to rs.getString("phone"),
                "address_line1" to rs.getString("address_line1"),
                "city" to rs.getString("city"),
                "postcode" to rs.getString("postcode"),
                "country" to rs.getString("country"),
                "notes" to rs.getString("notes"),
                "tenant_id" to rs.getObject("tenant_id", UUID::class.java).toString(),
                "firm_id" to rs.getObject("firm_id", UUID::class.java).toString(),
                "created_at" to rs.getTimestamp("created_at")?.toInstant()?.toString()
            )
        }.firstOrNull()

        if (current == null) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found"
            )
        }

        val cName = current["name"] as String
        val cType = current["client_type"] as String
        val cEmails = current["emails"] as List<String>
        val cPhone = current["phone"] as String?
        val cAddr1 = current["address_line1"] as String?
        val cCity = current["city"] as String?
        val cPostcode = current["postcode"] as String?
        val cCountry = current["country"] as String?
        val cNotes = current["notes"] as String?
        val cTenantId = current["tenant_id"] as String
        val cFirmId = current["firm_id"] as String

        if (cTenantId != tenantId.toString() || cFirmId != firmId.toString()) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN,
                "Cross-firm update not allowed"
            )
        }

        val newName = request.name ?: cName
        // Type is only validated when the caller actually supplies one. The
        // live database carries LEGACY types from the V21 client_parties
        // migration (INDIVIDUAL, TRADER — see the live data profile); a
        // field-only update on such a client must not be rejected for a
        // value it never touched. A supplied value must be one of the PRD
        // types (a deliberate normalization, which the audit trail records).
        val validTypes = setOf("LIMITED_COMPANY", "SOLE_TRADER", "PARTNERSHIP")
        val newType = request.clientType?.uppercase() ?: cType
        if (request.clientType != null && newType !in validTypes) {
            throw IllegalArgumentException("Invalid client type: $newType. Must be one of: $validTypes")
        }

        val newEmails = request.emails ?: cEmails
        if (newEmails.isEmpty()) {
            throw IllegalArgumentException("At least one email address is required")
        }
        val emailRegex = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        val invalidEmails = newEmails.filter { !emailRegex.matches(it) }
        if (invalidEmails.isNotEmpty()) {
            throw IllegalArgumentException("Invalid email format: ${invalidEmails.joinToString(", ")}")
        }
        val uniqueEmails = newEmails.map { it.lowercase() }
        if (uniqueEmails.distinct().size != uniqueEmails.size) {
            throw IllegalArgumentException("Duplicate email addresses are not allowed")
        }

        val newPostcode = request.postcode ?: cPostcode
        newPostcode?.let { pc ->
            val postcodeRegex = Regex("^[A-Z0-9 ]{1,20}$")
            if (!postcodeRegex.matches(pc)) {
                throw IllegalArgumentException("Invalid postcode format: $pc")
            }
        }

        val newCountry = request.country ?: cCountry
        newCountry?.let { c ->
            val countryRegex = Regex("^[A-Z]{2}$")
            if (!countryRegex.matches(c)) {
                throw IllegalArgumentException("Country must be a 2-letter ISO code (e.g. GB): $c")
            }
        }

        val nameChanged = request.name != null && request.name != cName
        if (nameChanged) {
            val duplicate = jdbc.query(
                """
                SELECT 1 FROM tenant_common.clients
                WHERE tenant_id = :t AND firm_id = :f
                  AND LOWER(name) = LOWER(:name) AND id != :cid AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("t" to tenantId, "f" to firmId, "name" to newName, "cid" to cid)
            ) { _, _ -> 1 }
            if (duplicate.isNotEmpty()) {
                throw ConflictException("Client '$newName' already exists in this firm")
            }
        }

        // `notes` ownership: omitted (null) PRESERVES the existing value — a
        // partial update can never silently clear firm-managed notes; an
        // explicit blank string CLEARS it (the UI "clear the notes" case);
        // a non-blank string replaces it. The audit trail records the
        // before/after in every case.
        val newNotes = when {
            request.notes == null -> cNotes
            request.notes.isBlank() -> null
            else -> request.notes.trim()
        }

        jdbc.update(
            """
            UPDATE tenant_common.clients
            SET name = :name,
                client_type = :type,
                emails = :emails::text[],
                phone = :phone,
                address_line1 = :addr1,
                city = :city,
                postcode = :postcode,
                country = :country,
                notes = :notes,
                updated_at = NOW()
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf(
                "name" to newName,
                "type" to newType,
                "emails" to newEmails.toTypedArray(),
                "phone" to (request.phone ?: cPhone),
                "addr1" to (request.addressLine1 ?: cAddr1),
                "city" to (request.city ?: cCity),
                "postcode" to newPostcode,
                "country" to (newCountry ?: "GB"),
                "notes" to newNotes,
                "cid" to cid,
                "tid" to tenantId,
                "fid" to firmId
            )
        )

        try {
            val before = mapOf(
                "name" to cName,
                "client_type" to cType,
                "emails" to cEmails,
                "phone" to cPhone,
                "address_line1" to cAddr1,
                "city" to cCity,
                "postcode" to cPostcode,
                "country" to cCountry,
                "notes" to cNotes
            )
            val after = mapOf(
                "name" to newName,
                "client_type" to newType,
                "emails" to newEmails,
                "phone" to (request.phone ?: cPhone),
                "address_line1" to (request.addressLine1 ?: cAddr1),
                "city" to (request.city ?: cCity),
                "postcode" to newPostcode,
                "country" to (newCountry ?: "GB"),
                "notes" to newNotes
            )
            val changes = before.entries.map { (k, v) ->
                k to mapOf("before" to v, "after" to after[k])
            }.toMap()

            audit.record(
                action = AuditRecorder.Actions.CLIENT_UPDATED,
                resourceType = "client",
                details = mapOf(
                    "client_id" to clientId,
                    "changes" to changes
                ),
                actorUserId = actingUserId(),
                resourceId = clientId
            )
        } catch (e: Exception) {
            // Audit failure must not break the business request
        }

        // 8. Fetch updated row
        return readClientResponse(cid, tenantId, firmId)
            ?: throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found"
            )
    }

    /** Shared read of one client (firm-scoped) + its dedicated file, as a
     *  [ClientResponse]. Includes the firm-managed `notes` and the
     *  system-generated `created_by`/`created_at` so the profile can show
     *  each field's source. */
    private fun readClientResponse(cid: UUID, tenantId: UUID, firmId: UUID): ClientResponse? {
        return jdbc.query(
            """
            SELECT c.id, c.name, c.client_type, c.emails, c.phone,
                   c.address_line1, c.city, c.postcode, c.country,
                   c.notes, c.status, c.created_by, c.created_at, c.updated_at,
                   cf.id AS client_file_id
            FROM tenant_common.clients c
            LEFT JOIN tenant_common.client_files cf
              ON cf.client_id = c.id AND cf.tenant_id = c.tenant_id
              AND cf.firm_id = c.firm_id AND cf.deleted_at IS NULL
              AND cf.matter_ref = 'DEFAULT'
            WHERE c.id = :cid AND c.tenant_id = :tid AND c.firm_id = :fid
              AND c.deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to cid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            ClientResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                name = rs.getString("name"),
                clientType = rs.getString("client_type"),
                emails = (rs.getArray("emails")?.array as? Array<String>)?.toList() ?: emptyList(),
                phone = rs.getString("phone"),
                address = ClientAddressResponse(
                    addressLine1 = rs.getString("address_line1"),
                    city = rs.getString("city"),
                    postcode = rs.getString("postcode"),
                    country = rs.getString("country")
                ),
                status = rs.getString("status"),
                notes = rs.getString("notes"),
                clientFileId = rs.getObject("client_file_id")?.toString(),
                createdAt = rs.getTimestamp("created_at")?.toInstant()?.toString() ?: "",
                updatedAt = rs.getTimestamp("updated_at")?.toInstant()?.toString() ?: "",
                createdBy = rs.getObject("created_by", UUID::class.java)?.toString()
            )
        }.firstOrNull()
    }

    // ── Access check ─────────────────────────────────────────────────────────

    fun canAccess(clientId: UUID): Boolean {
        val tenantId = tenant()
        val firmId = requireFirm()
        val userId = actingUserId() ?: return false

        if (canReadAllClients()) {
            return true
        }

        val isActive = jdbc.query(
            "SELECT status FROM tenant_common.users WHERE id = :id AND deleted_at IS NULL",
            mapOf("id" to UUID.fromString(userId))
        ) { rs, _ -> rs.getString("status") }.firstOrNull()
        if (isActive != "ACTIVE") return false

        val clientFileIds = jdbc.query(
            """
            SELECT id FROM tenant_common.client_files
            WHERE tenant_id = :tid AND firm_id = :fid
              AND client_id = :cid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("tid" to tenantId, "fid" to firmId, "cid" to clientId)
        ) { rs, _ -> rs.getObject("id", UUID::class.java).toString() }

        if (clientFileIds.isEmpty()) return false

        return clientFileIds.any { fileId ->
            try {
                checkFileAccessDirect(userId, fileId, tenantId, firmId)
            } catch (e: Exception) {
                false
            }
        }
    }

    private fun checkFileAccessDirect(userId: String, clientFileId: String, tenantId: UUID, firmId: UUID): Boolean {
        val directGrants = jdbc.query(
            """
            SELECT permission, expires_at FROM tenant_common.client_file_grants
            WHERE user_id = :uid AND client_file_id = :cfid
              AND tenant_id = :tid AND firm_id = :fid
              AND revoked_at IS NULL
            """.trimIndent(),
            mapOf("uid" to UUID.fromString(userId), "cfid" to UUID.fromString(clientFileId),
                  "tid" to tenantId, "fid" to firmId)
        ) { rs, _ ->
            rs.getString("permission") to rs.getTimestamp("expires_at")
        }

        val now = java.time.Instant.now()
        val hasDirectGrant = directGrants.any { (perm, expires) ->
            val expired = expires?.toInstant()?.isBefore(now) ?: false
            !expired && (perm == "read" || perm == "write")
        }
        if (hasDirectGrant) return true

        val workGroupGrants = jdbc.query(
            """
            SELECT permission FROM tenant_common.work_group_members
            WHERE user_id = :uid AND client_file_id = :cfid
              AND tenant_id = :tid AND firm_id = :fid
            """.trimIndent(),
            mapOf("uid" to UUID.fromString(userId), "cfid" to UUID.fromString(clientFileId),
                  "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getString("permission") }

        return workGroupGrants.any { it == "read" || it == "write" }
    }

    // ── List / Search ────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun list(request: ClientListRequest): ClientListResponse {
        val tenantId = tenant()
        val firmId = requireFirm()
        val userId = actingUserId()

        val conditions = mutableListOf<String>()
        val params = mutableMapOf<String, Any>("tid" to tenantId, "fid" to firmId)

        // Firm scoping is ENFORCED here, not by RLS: the clients table's
        // policy (V25) keys on tenant_id ONLY, so within a multi-firm tenant
        // every firm would otherwise list all the tenant's clients. All other
        // client reads are explicitly tenant + firm; keep this one in step.
        conditions.add("c.tenant_id = :tid AND c.firm_id = :fid")
        conditions.add("c.deleted_at IS NULL")

        if (!canReadAllClients() && userId != null) {
            val accessibleClientIds = getAccessibleClientIds(userId, tenantId, firmId)
            if (accessibleClientIds.isEmpty()) {
                return ClientListResponse(
                    clients = emptyList(),
                    pagination = PaginationMeta(
                        page = request.page,
                        size = request.size,
                        totalElements = 0,
                        totalPages = 0,
                        hasNext = false,
                        hasPrevious = false
                    )
                )
            }
            // ISSUE (SQL injection hardening): bind the accessible-id set as a
            // parameter instead of string-concatenating UUIDs into the SQL.
            // NamedParameterJdbcTemplate expands :ids to a positional
            // IN-list; a UUID array keeps every value parameterized.
            conditions.add("c.id IN (:ids)")
            params["ids"] = accessibleClientIds.toTypedArray()
        }

        request.search?.let { search ->
            if (search.isNotBlank()) {
                conditions.add("(LOWER(c.name) LIKE :search OR EXISTS (SELECT 1 FROM unnest(c.emails) AS e WHERE LOWER(e) LIKE :search))")
                params["search"] = "%${search.lowercase()}%"
            }
        }

        request.status?.let { status ->
            if (status.isNotBlank()) {
                conditions.add("c.status = :status")
                params["status"] = status.uppercase()
            }
        }

        // Archived clients are a separate lifecycle state: they are hidden
        // from normal listings unless the caller explicitly asks for them.
        if (request.archived) {
            conditions.add("c.status = 'ARCHIVED'")
        } else {
            conditions.add("c.status <> 'ARCHIVED'")
        }

        request.type?.let { type ->
            if (type.isNotBlank()) {
                conditions.add("c.client_type = :type")
                params["type"] = type.uppercase()
            }
        }

        val whereClause = conditions.joinToString(" AND ")

        val totalCount = jdbc.query(
            """
            SELECT COUNT(*) FROM tenant_common.clients c
            WHERE $whereClause
            """.trimIndent(),
            params
        ) { rs, _ -> rs.getLong(1) }.firstOrNull() ?: 0L

        val sortColumn = when (request.sortBy.lowercase()) {
            "name" -> "c.name"
            "clienttype" -> "c.client_type"
            "type" -> "c.client_type"
            "status" -> "c.status"
            "createdat" -> "c.created_at"
            "updatedat" -> "c.updated_at"
            else -> "c.created_at"
        }
        val sortDir = if (request.sortDirection.equals("ASC", ignoreCase = true)) "ASC" else "DESC"

        val offset = request.page * request.size
        val limit = request.size

        val clients = jdbc.query(
            """
            SELECT c.id, c.name, c.client_type, c.emails, c.phone,
                   c.address_line1, c.city, c.postcode, c.country,
                   c.notes, c.status, c.created_by, c.created_at, c.updated_at,
                   cf.id AS client_file_id
            FROM tenant_common.clients c
            LEFT JOIN tenant_common.client_files cf
              ON cf.client_id = c.id AND cf.tenant_id = c.tenant_id
              AND cf.firm_id = c.firm_id AND cf.deleted_at IS NULL
              AND cf.matter_ref = 'DEFAULT'
            WHERE $whereClause
            ORDER BY $sortColumn $sortDir
            LIMIT :limit OFFSET :offset
            """.trimIndent(),
            params + mapOf("limit" to limit, "offset" to offset)
        ) { rs, _ ->
            ClientResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                name = rs.getString("name"),
                clientType = rs.getString("client_type"),
                emails = (rs.getArray("emails")?.array as? Array<String>)?.toList() ?: emptyList(),
                phone = rs.getString("phone"),
                address = ClientAddressResponse(
                    addressLine1 = rs.getString("address_line1"),
                    city = rs.getString("city"),
                    postcode = rs.getString("postcode"),
                    country = rs.getString("country")
                ),
                status = rs.getString("status"),
                notes = rs.getString("notes"),
                clientFileId = rs.getObject("client_file_id")?.toString(),
                createdAt = rs.getTimestamp("created_at")?.toInstant()?.toString() ?: "",
                updatedAt = rs.getTimestamp("updated_at")?.toInstant()?.toString() ?: "",
                createdBy = rs.getObject("created_by", UUID::class.java)?.toString()
            )
        }

        val totalPages = if (request.size > 0) ((totalCount + request.size - 1) / request.size).toInt() else 0

        return ClientListResponse(
            clients = clients,
            pagination = PaginationMeta(
                page = request.page,
                size = request.size,
                totalElements = totalCount,
                totalPages = totalPages,
                hasNext = request.page < totalPages - 1,
                hasPrevious = request.page > 0
            )
        )
    }

    private fun getAccessibleClientIds(userId: String, tenantId: UUID, firmId: UUID): List<UUID> {
        val userUuid = UUID.fromString(userId)

        val directFileIds = jdbc.query(
            """
            SELECT DISTINCT cf.client_id
            FROM tenant_common.client_file_grants cfg
            JOIN tenant_common.client_files cf ON cf.id = cfg.client_file_id
            WHERE cfg.user_id = :uid AND cfg.tenant_id = :tid AND cfg.firm_id = :fid
              AND cfg.revoked_at IS NULL
              AND (cfg.expires_at IS NULL OR cfg.expires_at > NOW())
              AND cf.deleted_at IS NULL
            """.trimIndent(),
            mapOf("uid" to userUuid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getObject("client_id", UUID::class.java) }

        val workGroupFileIds = jdbc.query(
            """
            SELECT DISTINCT cf.client_id
            FROM tenant_common.work_group_members wgm
            JOIN tenant_common.client_files cf ON cf.id = wgm.client_file_id
            WHERE wgm.user_id = :uid AND wgm.tenant_id = :tid AND wgm.firm_id = :fid
              AND cf.deleted_at IS NULL
            """.trimIndent(),
            mapOf("uid" to userUuid, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getObject("client_id", UUID::class.java) }

        return (directFileIds + workGroupFileIds).distinct()
    }

    // ── Get by ID ────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun getById(clientId: String): ClientResponse {
        val tenantId = tenant()
        val firmId = requireFirm()
        val cid = UUID.fromString(clientId)

        if (!canAccess(cid)) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found or access denied"
            )
        }

        return readClientResponse(cid, tenantId, firmId)
            ?: throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Client not found"
            )
    }

    // ── Standard accountancy folder structure (client onboarding) ──────────

    /**
     * Seeds the standard accountancy folder structure under a new client file:
     * top-level "Accounts", "Documents", "Reports", plus a nested "Invoices"
     * under "Documents". Runs in the caller's transaction; a duplicate-path
     * race on idx_folders_path surfaces as a 409 (same tier as a manual
     * create-folder conflict) — it does NOT roll back the whole client create,
     * because the seeding happens after the client + client file are inserted
     * into the same transaction and the duplicate is a soft, expected condition.
     */
    private fun createStandardFolderStructure(clientFileId: UUID, tenantId: UUID, firmId: UUID) {
        val topLevel = listOf("Accounts", "Documents", "Reports")
        val nested = listOf("Invoices" to "Documents") // (childName, parentName)
        for (name in topLevel) {
            val id = UUID.randomUUID()
            jdbc.update(
                """
                INSERT INTO tenant_common.folders
                  (id, tenant_id, firm_id, client_file_id, name, parent_id, path, sort_order)
                VALUES (:id, :tid, :fid, :cfid, :name, NULL, :name, 0)
                """.trimIndent(),
                mapOf(
                    "id" to id, "tid" to tenantId, "fid" to firmId, "cfid" to clientFileId,
                    "name" to name
                )
            )
        }
        for ((child, parent) in nested) {
            val parentId = jdbc.query(
                "SELECT id FROM tenant_common.folders WHERE client_file_id = :cfid AND tenant_id = :tid AND name = :name AND deleted_at IS NULL",
                mapOf("cfid" to clientFileId, "tid" to tenantId, "name" to parent)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull() ?: continue
            val id = UUID.randomUUID()
            jdbc.update(
                """
                INSERT INTO tenant_common.folders
                  (id, tenant_id, firm_id, client_file_id, name, parent_id, path, sort_order)
                VALUES (:id, :tid, :fid, :cfid, :name, :pid, :path, 0)
                """.trimIndent(),
                mapOf(
                    "id" to id, "tid" to tenantId, "fid" to firmId, "cfid" to clientFileId,
                    "name" to child, "pid" to parentId, "path" to "$parent/$child"
                )
            )
        }
    }
}
