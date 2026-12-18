package com.haawks.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.haawks.core.dto.ClientFileResponse
import com.haawks.core.dto.CreateClientFileRequest
import com.haawks.core.exception.AccessDeniedException
import com.haawks.core.service.EvidenceExportService
import com.haawks.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.util.UUID
import com.haawks.core.dto.DocumentUploadResponse
import com.haawks.core.email.OutboxEventStore
import com.haawks.core.exception.NotFoundException
import com.haawks.core.exception.PayloadTooLargeException
import com.haawks.core.storage.FileIntegrityValidator
import com.haawks.core.storage.Sha256
import com.haawks.core.storage.WasabiStorageService
import org.slf4j.LoggerFactory
import org.springframework.boot.servlet.autoconfigure.MultipartProperties
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import java.io.InputStream
import java.time.Instant

@Service
class ClientFileService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val grantService: ClientFileGrantService,
    private val evidenceExportService: EvidenceExportService,
    private val wasabiStorageService: WasabiStorageService,
    private val audit: AuditRecorder,
    private val txManager: PlatformTransactionManager,
    private val multipartProperties: MultipartProperties,
    /** P0-1: the transactional outbox half of the `DOCUMENT_CAPTURED`
     *  producer — the CAPTURED flip + outbox row commit in ONE transaction
     *  (no commit→publish window); delivery to Kafka is the
     *  [com.haawks.core.email.OutboxDispatcher]'s job. */
    private val outboxStore: OutboxEventStore
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** The document insert runs in its OWN transaction so its commit is a
     *  discrete, catchable step: if it fails after the Wasabi object is already
     *  stored, we compensate (delete the orphan) rather than leaving a record
     *  pointing at missing storage, or an orphan object. */
    private val txTemplate = TransactionTemplate(txManager)

    /** Response holder for a document download: metadata (for headers) plus
     *  the live Wasabi stream the controller streams to the client. The caller
     *  is responsible for closing [contentStream]. */
    data class DocumentDownload(
        val documentId: String,
        val clientFileId: String,
        val originalName: String,
        val mimeType: String?,
        val sizeBytes: Long,
        val version: Int,
        val contentStream: InputStream
    ) {
        /** A Wasabi `ResponseInputStream` is Sdk-autoCloseable; expose as a
         *  plain `java.io.Closeable` so callers close it without touching the
         *  AWS type. */
        fun close() { contentStream.close() }
    }

    // ── Permission helpers ────────────────────────────────────────────────────

    private fun callerPermissions(): String {
        return (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.request?.getAttribute("X-Role-Permissions") as? String ?: "[]"
    }

    private fun requirePermission(required: String) {
        val permsJson = callerPermissions()
        val has = try {
            val perms: List<String> = jacksonObjectMapper()
                .readValue(permsJson, jacksonObjectMapper()
                    .typeFactory.constructCollectionType(List::class.java, String::class.java))
            perms.contains("*") || perms.contains(required)
        } catch (e: Exception) { false }

        if (!has) {
            auditDeny(required)
            throw AccessDeniedException("Missing permission: $required")
        }
    }

    private fun auditDeny(required: String) {
        val tenantId = TenantContext.tenantId() ?: return
        try {
            jdbc.update(
                """
                INSERT INTO tenant_common.audit_events
                  (id, tenant_id, firm_id, actor_user_id, actor_type, action, resource_type, details, occurred_at)
                VALUES
                  (gen_random_uuid(), :tid::uuid,
                   CASE WHEN :fid = '' THEN NULL ELSE :fid::uuid END,
                   CASE WHEN :aid = '' THEN NULL ELSE :aid::uuid END,
                   'USER', 'security.rbac_denied', 'client_file',
                   :details, NOW())
                """.trimIndent(),
                mapOf(
                    "tid" to tenantId,
                    "fid" to (TenantContext.firmId() ?: ""),
                    "aid" to (callerUserId() ?: ""),
                    "details" to jacksonObjectMapper()
                        .writeValueAsString(mapOf("required" to required, "resource" to "client_file"))
                )
            )
        } catch (e: Exception) { /* audit failure must not mask the deny */ }
    }

    private fun callerUserId(): String? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.request?.getAttribute("X-User-ID") as? String

    /**
     * Object-level check: does this caller have a file grant?
     *
     * Two-tier model (§405/§406):
     *   - Role-level: checked by the controller's @RequirePermission (RBACInterceptor)
     *   - Object-level: direct grant OR work-group membership grant, checked here.
     *   - Bypass: a caller whose role carries "*" (FIRM_ADMIN) is unrestricted
     *     at the object level — the doc's "Staff start with no client-file
     *     grant" applies to staff, not to the firm's own admin.
     */
    private fun requireFileAccess(clientFileId: UUID, requiredPermission: String) {
        val userId = callerUserId()
            ?: throw AccessDeniedException("Unauthenticated")
        // §407: a deactivated account holds no access — checked live (not via
        // the JWT), so deactivation cuts the session off immediately.
        if (!grantService.isStatusActive(userId)) {
            auditDeny("account:active")
            throw AccessDeniedException("Account is deactivated")
        }
        if (bypassesGrants()) return
        val hasAccess = grantService.hasAccess(userId, clientFileId.toString(), requiredPermission)
        if (!hasAccess) {
            auditDeny(requiredPermission)
            throw AccessDeniedException(
                "You don't have write access to this client file. Ask your firm admin to assign you to this client."
            )
        }
    }

    /** True when the caller's role grants "*" or the file-read permission directly. */
    private fun bypassesGrants(): Boolean {
        val perms = try {
            jacksonObjectMapper().readValue(
                callerPermissions(),
                jacksonObjectMapper().typeFactory.constructCollectionType(List::class.java, String::class.java)
            ) as List<String>
        } catch (e: Exception) { emptyList() }
        return perms.contains("*")
    }

    // ── Public object-level enforcement for sibling services ───────────────
    // FolderService / FileService pre-resolve the client file (tenant-scoped)
    // then enforce the caller's access explicitly; the private [requireFileAccess]
    // below does the same but resolves the id itself.

    /** Resolve + verify a client file exists in THIS tenant + firm, else 403/404. */
    fun resolveClientFile(clientFileId: UUID): UUID {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val row = jdbc.query(
            """
            SELECT id FROM tenant_common.client_files
            WHERE id = :id AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("id" to clientFileId, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
            ?: throw AccessDeniedException("Client file not found")
        return row
    }

    /** Public caller id (for sibling services that enforce grants directly). */
    fun callerUserIdForGrants(): String? = callerUserId()

    /**
     * Firm-wide content de-duplication: true when ANY live document row in
     * this tenant + firm (client file or general inbox) already carries the
     * given SHA-256. Used by [upload] / [uploadInbox] to refuse identical
     * content under a DIFFERENT filename before any byte reaches storage —
     * no new document or version is created.
     *
     * `deleted_at IS NULL` so a soft-deleted file does not block re-uploading
     * its content; `sha256` is a plain indexed column, and the caller passes
     * a lowercase `Sha256.hex` value (matching `firmHasSha256`'s equality
     * convention).
     */
    private fun firmHasContent(tenantId: UUID, firmId: UUID, sha256: String): Boolean {
        // COUNT(1) (not `SELECT 1`) so the firm-wide content check is
        // distinguishable from the per-document "record exists" probes.
        val rows = jdbc.query(
            "SELECT COUNT(1) FROM tenant_common.files " +
                "WHERE tenant_id = :tid AND firm_id = :fid AND sha256 = :sha AND deleted_at IS NULL",
            mapOf("tid" to tenantId, "fid" to firmId, "sha" to sha256)
        ) { rs, _ -> rs.getInt(1) > 0 }
        return rows.firstOrNull() == true
    }

    /** The live active-account check (§407) exposed for sibling read paths
     *  (the General Inbox document surface) that must fail closed when the
     *  caller's account has been deactivated. */
    fun accountIsActive(userId: String): Boolean = grantService.isStatusActive(userId)

    /** Object-level enforcement: the caller must be ACTIVE and hold either the
     *  "*" wildcard or a grant matching [required] on [clientFileId]. Throws
     *  [AccessDeniedException] otherwise; the denial is audit-sealed.
     *
     *  [clientFileId] is nullable: a null client file (a General Inbox
     *  document, `files.client_file_id IS NULL`) has no object-level grant to
     *  check — the active-account + role-tier gates above are its boundary,
     *  exactly as with [uploadInbox]. A non-null id still requires a grant
     *  (or the "*" bypass). */
    fun enforceObjectGrant(clientFileId: UUID?, userId: String, required: String) {
        if (userId.isBlank()) throw AccessDeniedException("Unauthenticated")
        if (!grantService.isStatusActive(userId)) {
            auditDeny("account:active")
            throw AccessDeniedException("Account is deactivated")
        }
        if (bypassesGrants()) return
        if (clientFileId == null) return
        val has = grantService.hasAccess(userId, clientFileId.toString(), required)
        if (!has) {
            auditDeny(required)
            throw AccessDeniedException("No client-file grant for $clientFileId")
        }
    }

    /** Non-throwing twin of [enforceObjectGrant]: true when the ACTIVE
     *  caller holds the "*" wildcard or a [required] grant on the file.
     *  Used by batch flows (e.g. purge-all) that must SKIP what they may
     *  not touch rather than abort. A null client file passes (no
     *  object-level grant applies — the active-account gate is the boundary). */
    fun canAccess(clientFileId: UUID?, userId: String, required: String): Boolean {
        if (userId.isBlank() || !grantService.isStatusActive(userId)) return false
        if (bypassesGrants()) return true
        if (clientFileId == null) return true
        return grantService.hasAccess(userId, clientFileId.toString(), required)
    }

    // ── File operations with enforced permissions ─────────────────────────────

    @Transactional(readOnly = true)
    fun get(id: UUID): ClientFileResponse {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        requirePermission("client_file:read")
        requireFileAccess(id, "read")

        val file = queryFile(id, tenantId)
        return file.copy(folders = getFolders(id, tenantId))
    }

    private fun queryFile(id: UUID, tenantId: UUID): ClientFileResponse {
        return jdbc.query(
            """
            SELECT cf.id, cf.client_id, cf.matter_ref, cf.name, cf.description,
                   cf.classification, cf.tags, cf.created_at
            FROM tenant_common.client_files cf
            WHERE cf.id = :id AND cf.tenant_id = :tenantId AND cf.deleted_at IS NULL
            """.trimIndent(),
            mapOf("id" to id, "tenantId" to tenantId)
        ) { rs, _ ->
            ClientFileResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                clientId = rs.getObject("client_id", UUID::class.java).toString(),
                matterRef = rs.getString("matter_ref"),
                name = rs.getString("name"),
                description = rs.getString("description"),
                classification = rs.getString("classification"),
                tags = (rs.getArray("tags")?.array as? Array<String>)?.toList() ?: emptyList(),
                createdAt = rs.getTimestamp("created_at").toInstant()
            )
        }.firstOrNull() ?: throw NoSuchElementException("ClientFile not found: $id")
    }

    /** Root + nested folders under a client file (deleted rows excluded). */
    private fun getFolders(clientFileId: UUID, tenantId: UUID): List<com.haawks.core.dto.ClientFileFolderResponse> {
        return jdbc.query(
            """
            SELECT f.id, f.name, f.parent_id, f.path, f.sort_order
            FROM tenant_common.folders f
            WHERE f.client_file_id = :cfid AND f.tenant_id = :tid AND f.deleted_at IS NULL
            ORDER BY f.sort_order, f.name
            """.trimIndent(),
            mapOf("cfid" to clientFileId, "tid" to tenantId)
        ) { rs, _ ->
            com.haawks.core.dto.ClientFileFolderResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                name = rs.getString("name"),
                parentId = rs.getObject("parent_id", UUID::class.java)?.toString(),
                path = rs.getString("path"),
                sortOrder = rs.getInt("sort_order")
            )
        }
    }

    /**
     * Phase 5: the client-scoped view of the dedicated client file.
     *
     * GET /clients/{clientId}/file —
     *  1. Verifies the client row exists in THIS tenant + firm (404 otherwise;
     *     a foreign-tenant clientId is indistinguishable from a missing one,
     *     so no cross-tenant existence leaks).
     *  2. Self-heals the invariant "every client has exactly one dedicated
     *     file": if the DEFAULT file is missing (legacy client, pre-Phase-3
     *     data) it is created here — race-safe via the unique index
     *     (idx_client_files_dedicated, V22) on (tenant, client, matter_ref).
     *  3. Enforces the object-level grant model exactly like [get]: staff
     *     need a read grant (direct or via work group) or the "*" wildcard.
     */
    @Transactional
    fun getByClient(clientId: UUID): ClientFileResponse {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        // 1. Client relationship check: same tenant + firm, not deleted.
        val clientName = jdbc.query(
            """
            SELECT c.name FROM tenant_common.clients c
            WHERE c.id = :cid AND c.tenant_id = :tid AND c.firm_id = :fid AND c.deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to clientId, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getString("name") }.firstOrNull()
            ?: throw NoSuchElementException("Client not found: $clientId")

        // 2. Find-or-create the dedicated (matter_ref='DEFAULT') file.
        val fileId = findOrCreateDedicatedFile(clientId, tenantId, firmId, clientName)

        // 3. Object-level access (staff need a read grant; "*" bypasses).
        requireFileAccess(fileId, "read")

        return queryFile(fileId, tenantId).copy(folders = getFolders(fileId, tenantId))
    }

    private fun findOrCreateDedicatedFile(clientId: UUID, tenantId: UUID, firmId: UUID, clientName: String): UUID {
        val existing = jdbc.query(
            """
            SELECT id FROM tenant_common.client_files
            WHERE client_id = :cid AND tenant_id = :tid AND firm_id = :fid
              AND matter_ref = 'DEFAULT' AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to clientId, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
        if (existing != null) return existing

        val newId = UUID.randomUUID()
        try {
            jdbc.update(
                """
                INSERT INTO tenant_common.client_files
                  (id, tenant_id, firm_id, client_id, matter_ref, name, description, status, tags, created_by)
                VALUES
                  (:id, :tid, :fid, :cid, 'DEFAULT',
                   'Default File - ' || :clientName,
                   'Auto-created dedicated client file', 'ACTIVE', '{}', :createdBy)
                """.trimIndent(),
                mapOf(
                    "id" to newId, "tid" to tenantId, "fid" to firmId,
                    "cid" to clientId, "clientName" to clientName,
                    "createdBy" to callerUserId()?.let { UUID.fromString(it) }
                )
            )
            return newId
        } catch (e: org.springframework.dao.DuplicateKeyException) {
            // A concurrent caller created it first — re-select (the unique
            // index guarantees exactly one dedicated file per client).
            return jdbc.query(
                """
                SELECT id FROM tenant_common.client_files
                WHERE client_id = :cid AND tenant_id = :tid AND firm_id = :fid
                  AND matter_ref = 'DEFAULT' AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("cid" to clientId, "tid" to tenantId, "fid" to firmId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.first()
        }
    }

    /**
     * Admin-side (no object-grant check): locate the client's dedicated file,
     * self-healing a missing one. Verifies the client exists in this
     * tenant + firm (404 otherwise) — used by the Phase 6 assignment API,
     * where "assign a user to a client" means granting them the dedicated
     * file (the existing object-level access model, §405/§406).
     */
    @Transactional
    fun dedicatedFileIdFor(clientId: UUID): UUID {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val clientName = jdbc.query(
            """
            SELECT c.name FROM tenant_common.clients c
            WHERE c.id = :cid AND c.tenant_id = :tid AND c.firm_id = :fid AND c.deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to clientId, "tid" to tenantId, "fid" to firmId)
        ) { rs, _ -> rs.getString("name") }.firstOrNull()
            ?: throw NoSuchElementException("Client not found: $clientId")
        return findOrCreateDedicatedFile(clientId, tenantId, firmId, clientName)
    }

    @Transactional(readOnly = true)
    fun list(): List<ClientFileResponse> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        requirePermission("client_file:read")
        val userId = callerUserId()!!

        val allFiles = jdbc.query(
            """
            SELECT cf.id, cf.client_id, cf.matter_ref, cf.name, cf.description,
                   cf.classification, cf.tags, cf.created_at
            FROM tenant_common.client_files cf
            WHERE cf.tenant_id = :tenantId AND cf.firm_id = :firmId AND cf.deleted_at IS NULL
            ORDER BY cf.created_at DESC
            """.trimIndent(),
            mapOf("tenantId" to tenantId, "firmId" to firmId)
        ) { rs, _ ->
            ClientFileResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                clientId = rs.getObject("client_id", UUID::class.java).toString(),
                matterRef = rs.getString("matter_ref"),
                name = rs.getString("name"),
                description = rs.getString("description"),
                classification = rs.getString("classification"),
                tags = (rs.getArray("tags")?.array as? Array<String>)?.toList() ?: emptyList(),
                createdAt = rs.getTimestamp("created_at").toInstant()
            )
        }

        // Object-level filter: only files the caller has a grant for.
        // Bypass: FIRM_ADMIN ("*") sees the whole firm catalog — but only
        // while ACTIVE (deactivated members see nothing, see requireFileAccess).
        if (bypassesGrants()) {
            if (!grantService.isStatusActive(userId)) {
                return emptyList()
            }
            return allFiles
        }
        return allFiles.filter { file -> grantService.hasAccess(userId, file.id, "read") }
    }

    @Transactional
    fun create(request: CreateClientFileRequest): ClientFileResponse {
        requirePermission("client_file:write")
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        // BUG-1 guard: the referenced CLIENT must exist in this caller's own
        // tenant + firm, else a wildcard caller from tenant A could create a
        // client file on tenant B's client. Reads of foreign clients already
        // 404 via tenant-scoped SELECTs; the create path must fail the same
        // way (404) rather than stamping A's tenant/firm onto B's client.
        val clientOwned = jdbc.query(
            """
            SELECT 1 FROM tenant_common.clients
            WHERE id = :cid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("cid" to UUID.fromString(request.clientId), "tid" to tenantId, "fid" to firmId)
        ) { _, _ -> 1 }
        if (clientOwned.isEmpty()) {
            throw NotFoundException("Client ${request.clientId} not found")
        }
        // Object level (V30): a wildcard caller (FIRM_ADMIN) may create files
        // for any client in the firm. Everyone else — including STAFF, which
        // now carries the client_file:write capability — may only create a
        // SECONDARY file on a client whose DEDICATED file they already hold a
        // write grant on. This is what keeps a staff write capability from
        // turning into "create arbitrary client files across the firm": the
        // per-client grant (the Phase-6 assignment / work-group membership)
        // remains the deciding factor.
        if (!bypassesGrants()) {
            val userId = callerUserId()
                ?: throw AccessDeniedException("Unauthenticated")
            val dedicated = jdbc.query(
                """
                SELECT id FROM tenant_common.client_files
                WHERE client_id = :cid AND tenant_id = :tid AND firm_id = :fid
                  AND matter_ref = 'DEFAULT' AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("cid" to UUID.fromString(request.clientId), "tid" to tenantId, "fid" to firmId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }
                .firstOrNull()
            // Fail closed when the client has no dedicated file yet: a staff
            // write grant can only reference an existing file, so no grant
            // can cover a not-yet-created dedicated file.
            val granted = dedicated != null && grantService.hasAccess(userId, dedicated.toString(), "write")
            if (!granted) {
                auditDeny("client_file:write (no dedicated-file grant for ${request.clientId})")
                throw AccessDeniedException("No write grant on this client's file")
            }
        }

        // A client has exactly ONE dedicated file (matter_ref = 'DEFAULT'):
        // the auto-created one from client onboarding. Refuse a second one —
        // backstopped by the partial unique index idx_client_files_dedicated
        // (V22) against races between this check and the INSERT.
        if (request.matterRef.equals("DEFAULT", ignoreCase = true)) {
            val hasDedicated = jdbc.query(
                """
                SELECT 1 FROM tenant_common.client_files
                WHERE client_id = :cid AND tenant_id = :tid AND firm_id = :fid
                  AND matter_ref = 'DEFAULT' AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("cid" to UUID.fromString(request.clientId), "tid" to tenantId, "fid" to firmId)
            ) { _, _ -> 1 }
            if (hasDedicated.isNotEmpty()) {
                throw com.haawks.core.exception.ConflictException(
                    "Client '${request.clientId}' already has a dedicated (DEFAULT) client file"
                )
            }
        }

        val id = UUID.randomUUID()

        jdbc.update(
            """
            INSERT INTO tenant_common.client_files
              (id, tenant_id, firm_id, client_id, matter_ref, name, description, classification, tags)
            VALUES (:id, :tid, :fid, :cid, :mr, :n, :d, :c, :t)
            """.trimIndent(),
            mapOf(
                "id" to id, "tid" to tenantId, "fid" to firmId,
                "cid" to UUID.fromString(request.clientId),
                "mr" to request.matterRef, "n" to request.name,
                "d" to request.description, "c" to request.classification,
                "t" to (request.tags ?: emptyList()).toTypedArray()
            )
        )

        return ClientFileResponse(
            id = id.toString(), clientId = request.clientId,
            matterRef = request.matterRef, name = request.name,
            description = request.description, classification = request.classification,
            tags = request.tags ?: emptyList(), createdAt = java.time.Instant.now()
        )
    }

    // ── Preview / download / export (§405) ────────────────────────────────────

    @Transactional(readOnly = true)
    fun preview(id: UUID): Map<String, Any?> {
        requirePermission("client_file:preview")
        requireFileAccess(id, "read")
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)

        // The files table has no classification column — it lives on the
        // parent client_files row, so join to fetch it. LEFT JOIN: a client
        // file with no versions yet still previews as an empty envelope.
        val row = jdbc.query(
            """
            SELECT f.filename, f.original_name, f.size_bytes, cf.classification,
                   f.mime_type, f.uploaded_at
            FROM tenant_common.files f
            JOIN tenant_common.client_files cf
              ON cf.id = f.client_file_id AND cf.tenant_id = f.tenant_id
            WHERE f.client_file_id = :id AND f.tenant_id = :tid AND f.deleted_at IS NULL
            ORDER BY f.uploaded_at DESC
            LIMIT 1
            """.trimIndent(),
            mapOf("id" to id, "tid" to tenantId)
        ) { rs, _ ->
            mapOf(
                "filename" to rs.getString("filename"),
                "name" to rs.getString("original_name"),
                "sizeBytes" to rs.getLong("size_bytes"),
                "classification" to rs.getString("classification"),
                "mimeType" to rs.getString("mime_type"),
                "uploadedAt" to rs.getTimestamp("uploaded_at")?.toInstant()?.toString()
            )
        }.firstOrNull()

        return row ?: mapOf(
            "clientFileId" to id.toString(),
            "message" to "No file versions uploaded yet"
        )
    }

    @Transactional(readOnly = true)
    fun download(id: UUID): Map<String, Any?> {
        requirePermission("client_file:download")
        requireFileAccess(id, "download")
        return mapOf(
            "message" to "Download authorized",
            "clientFileId" to id.toString(),
            "note" to "Object storage retrieval wired in P2"
        )
    }

    // ── Document storage (Sprint 3: real upload/download over Wasabi) ───────

    /**
     * Upload one document into a client file.
     *
     * Ordering (per the compensation design in [txTemplate]):
     *  1. role + object-level authorization (write)
     *  1b. TENANT+FIRM OWNERSHIP: the target client file must exist in the
     *      caller's own tenant + firm ([resolveClientFile], the same
     *      tenant-qualified guard FolderService / DocumentOpsService apply).
     *      A FIRM_ADMIN's "*" wildcard bypasses the object-grant check, so
     *      without this guard a wildcard caller from tenant A could write a
     *      document row stamped with A's tenant/firm onto tenant B's
     *      client file id (BUG-1, the Week-4 audit). Reads are already safe
     *      (tenant-scoped SELECTs → 404); the write path needed the check.
     *  2. size gate vs the configured multipart caps → 413
     *  3. SHA-256 while the stream is still open
     *  4. Wasabi PUT (storage key is tenant-scoped, so no cross-tenant key
     *     guessing is possible even if a caller forges the path)
     *  5. the `files` + `file_versions` insert in its OWN transaction
     *  6. compensation: if the insert fails, the stored object is deleted so
     *     no orphan exists; if the PUT fails, nothing was written
     */
    fun upload(clientFileId: UUID, file: MultipartFile, folderId: UUID? = null): DocumentUploadResponse {
        requirePermission("client_file:write")
        requireFileAccess(clientFileId, "write")
        // BUG-1 guard: reject a foreign-tenant/foreign-firm client-file id
        // before any bytes touch storage or the DB (403, no foreign data
        // exposed). For same-tenant callers this is the row they already
        // operate on, so it is a no-op cost-wise and changes no behaviour.
        resolveClientFile(clientFileId)
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        // Optional target folder: must be a live folder under THIS client
        // file + tenant (a foreign-folder id finds nothing and is rejected),
        // so an upload can never land in another file's or tenant's tree.
        val targetFolderId: UUID? = folderId?.let { fid ->
            val row = jdbc.query(
                """
                SELECT id FROM tenant_common.folders
                WHERE id = :fid AND client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("fid" to fid, "cfid" to clientFileId, "tid" to tenantId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
                ?: throw NotFoundException("Folder $fid not found in client file $clientFileId")
            row
        }

        // 2. Size gate — the same caps Spring enforces on the multipart
        //    boundary, so a caller cannot out-stream the configured limit.
        val maxBytes = multipartProperties.maxFileSize.toBytes()
        val contentLength = file.size
        if (contentLength <= 0L) {
            throw IllegalArgumentException("Uploaded file is empty")
        }
        if (contentLength > maxBytes) {
            throw PayloadTooLargeException(
                "File exceeds the maximum allowed size (${contentLength} > ${maxBytes} bytes)"
            )
        }

        val content = file.inputStream.readBytes()

        // 3. SHA-256 (stored on the `files`/`file_versions` rows) + the
        //    three-signal file-type gate (extension, declared MIME, magic
        //    bytes). The gate runs BEFORE any storage write, so a rejected
        //    type never reaches Wasabi and no DB row is created.
        val sha256 = Sha256.hex(content)
        FileIntegrityValidator.validate(
            prefix = content.take(FileIntegrityValidator.PREFIX_LENGTH).toByteArray(),
            originalFilename = file.originalFilename,
            declaredMime = file.contentType
        )

        // 4. Storage first, tenant-scoped key.
        val documentId = UUID.randomUUID()
        val safeName = (file.originalFilename ?: "document").replace(Regex("""[\\/:*?"<>]"""), "_")
        val storageKey = "$tenantId/$firmId/$clientFileId/$documentId-$safeName"
        val mimeType = file.contentType ?: "application/octet-stream"


        // 5. Metadata insert — its own transaction so its commit is a
        //    discrete, catchable step (compensation below).
        //
        // Auto-versioning (§7.4 acceptance: "re-uploading creates a new
        // version"): if this client file already has a live document with the
        // same original name, the upload becomes the NEXT version of that
        // document row (the row is updated in place; the old object is kept
        // for restore). Otherwise it is a brand-new document at version 1.
        val uploadedBy = callerUserId()?.let { UUID.fromString(it) }
        val originalName = (file.originalFilename ?: safeName).take(500)

        // Auto-versioning (§7.4: re-upload of the same file → a new version of
        // the SAME document row) is scoped to the folder the user actually
        // selected. Without this folder scope a re-upload of a name that
        // already exists deeper in the tree would version-bump that deep doc
        // and the file would stay in the deep folder regardless of the
        // selection — the "upload lands in the deepest subfolder" defect.
        // Same name + same folder → new version; same name in a different
        // folder (or root) → a brand-new document in the selected folder.
        val existingFolderFilter =
            if (targetFolderId != null) " AND folder_id = :fid" else " AND folder_id IS NULL"
        val existing = jdbc.query(
            """
            SELECT id, version, sha256 FROM tenant_common.files
            WHERE client_file_id = :cfid AND tenant_id = :tid
              AND original_name = :name AND deleted_at IS NULL$existingFolderFilter
            ORDER BY uploaded_at DESC LIMIT 1
            """.trimIndent(),
            mapOf(
                "cfid" to clientFileId, "tid" to tenantId, "name" to originalName,
                "fid" to (targetFolderId ?: UUID(0, 0))
            )
        ) { rs, _ ->
            Triple(
                rs.getObject("id", UUID::class.java),
                rs.getInt("version"),
                rs.getString("sha256")
            )
        }.firstOrNull()

        // Firm-wide content de-dup (QA): re-uploading IDENTICAL content under
        // ANY name (client file or general inbox) is refused before a byte
        // reaches storage — no new document or version is created. This is the
        // same semantic the bulk import uses (CONTENT_ALREADY_CAPTURED skip),
        // and it subsumes the same-name re-upload case. A re-upload with the
        // same name but DIFFERENT content still version-bumps below.
        if (firmHasContent(tenantId, firmId, sha256)) {
            throw com.haawks.core.exception.ConflictException("Duplicate file detected – this file already exists.")
        }
        wasabiStorageService.upload(storageKey, content.inputStream(), contentLength, mimeType)
        try {
            txTemplate.execute {
                if (existing != null) {
                    val (prevDocId, prevVersion, _) = existing
                    val newVersion = prevVersion + 1
                    jdbc.update(
                        """
                        UPDATE tenant_common.files
                        SET version = :v, storage_key = :key, mime_type = :mime,
                            size_bytes = :size, sha256 = :sha, is_latest = TRUE,
                            uploaded_by = :by, uploaded_at = NOW()
                        WHERE id = :id AND tenant_id = :tid
                        """.trimIndent(),
                        mapOf(
                            "v" to newVersion, "key" to storageKey, "mime" to mimeType,
                            "size" to contentLength, "sha" to sha256, "by" to uploadedBy,
                            "id" to prevDocId, "tid" to tenantId
                        )
                    )
                    jdbc.update(
                        """
                        INSERT INTO tenant_common.file_versions
                          (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by, change_note)
                        VALUES
                          (:id, :fid2, :version, :filename, :storageKey, :size, :sha, :uploadedBy, 'Re-uploaded')
                        """.trimIndent(),
                        mapOf(
                            "id" to UUID.randomUUID(), "fid2" to prevDocId, "version" to newVersion,
                            "filename" to safeName, "storageKey" to storageKey,
                            "size" to contentLength, "sha" to sha256, "uploadedBy" to uploadedBy
                        )
                    )
                } else {
                    val version = 1
                    jdbc.update(
                        """
                        INSERT INTO tenant_common.files
                          (id, tenant_id, firm_id, client_file_id, folder_id, filename, original_name,
                           mime_type, size_bytes, sha256, storage_key, storage_backend,
                           version, is_latest, uploaded_by, uploaded_at)
                        VALUES
                          (:id, :tid, :fid, :cfid, :folderId, :filename, :originalName,
                           :mime, :size, :sha, :storageKey, 'wasabi',
                           :version, TRUE, :uploadedBy, :uploadedAt)
                        """.trimIndent(),
                        mapOf(
                            "id" to documentId, "tid" to tenantId, "fid" to firmId,
                            "cfid" to clientFileId, "folderId" to targetFolderId,
                            "filename" to (safeName.take(500)),
                            "originalName" to originalName,
                            "mime" to mimeType, "size" to contentLength, "sha" to sha256,
                            "storageKey" to storageKey, "version" to version,
                            "uploadedBy" to uploadedBy, "uploadedAt" to java.sql.Timestamp.from(Instant.now())
                        )
                    )
                    jdbc.update(
                        """
                        INSERT INTO tenant_common.file_versions
                          (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by)
                        VALUES
                          (:id, :fid2, :version, :filename, :storageKey, :size, :sha, :uploadedBy)
                        """.trimIndent(),
                        mapOf(
                            "id" to UUID.randomUUID(), "fid2" to documentId, "version" to 1,
                            "filename" to safeName, "storageKey" to storageKey,
                            "size" to contentLength, "sha" to sha256, "uploadedBy" to uploadedBy
                        )
                    )
                }
                null
            }
        } catch (e: Exception) {
            // 6. Compensate: never leave an orphan object with no metadata row.
            try { wasabiStorageService.delete(storageKey) } catch (ignored: Exception) { log.warn("Compensation: failed to delete orphan $storageKey", ignored) }
            throw e
        }

        val finalDocumentId = existing?.first ?: documentId
        val finalVersion = if (existing != null) existing.second + 1 else 1

        try {
            audit.record(
                action = AuditRecorder.Actions.DOCUMENT_UPLOADED,
                resourceType = "file",
                details = mapOf(
                    "document_id" to finalDocumentId.toString(),
                    "client_file_id" to clientFileId.toString(),
                    "sha256" to sha256,
                    "size_bytes" to contentLength,
                    "version" to finalVersion,
                    "is_reupload" to (existing != null)
                ),
                actorUserId = callerUserId(),
                resourceId = finalDocumentId.toString()
            )
        } catch (e: Exception) {
            log.warn("audit record failed after upload of $finalDocumentId", e)
        }

        // Sprint 4: register the freshly-stored document in the capture
        // workflow. Runs AFTER the document row is committed (so the record
        // is durable) and is fully fault-tolerant: a capture failure must
        // never fail the Sprint-3 upload. It reports back the resulting
        // capture status so the API response reflects it.
        val captureStatus = registerDocumentCapture(
            documentId = finalDocumentId,
            clientFileId = clientFileId,
            clientFileIdParam = clientFileId.toString(),
            uploadSource = "client_file_upload",
            version = finalVersion,
            originalName = originalName,
            mimeType = mimeType,
            sizeBytes = contentLength,
            sha256 = sha256,
            storageKey = storageKey,
            uploadedBy = uploadedBy,
            tenantId = tenantId,
            firmId = firmId
        )

        return DocumentUploadResponse(
            documentId = finalDocumentId.toString(),
            clientFileId = clientFileId.toString(),
            originalName = file.originalFilename ?: safeName,
            filename = safeName,
            mimeType = mimeType,
            sizeBytes = contentLength,
            sha256 = sha256,
            storageBackend = "wasabi",
            version = finalVersion,
            uploadedAt = Instant.now(),
            captureStatus = captureStatus
        )
    }

    /**
     * Phase 1 / MVP PRD §6.7 Mode A: upload one document into the GENERAL
     * INBOX TRAY — firm-level intake with NO client pre-assignment.
     *
     * Same pre-storage chain as [upload] (role check, live account check,
     * size gate, SHA-256, magic-byte gate, tenant/firm storage-first
     * compensation), but:
     *  - `files.client_file_id` is NULL (V32 made it nullable; a fake
     *    client / client file is never created);
     *  - auto-versioning only matches other inbox rows (client_file_id
     *    NULL in the same tenant + firm) — an inbox re-upload never
     *    versions a document that belongs to a client file, and vice
     *    versa;
     *  - capture registers with `upload_source='inbox'`, a NULL
     *    `client_file_id`/`client_id`, and the DOCUMENT_CAPTURED outbox
     *    payload OMITS `clientFileId` so the capture pipeline treats it
     *    as "no pre-assigned client — run client matching".
     *
     * The inbox is firm storage: no object-level client-file grant
     * applies (there is none to reference). Authorization is the
     * role-level `client_file:write` capability + the active-account
     * check; the BUG-1 surface does not exist here because no
     * client-file id is accepted from the request at all. Tenant/firm
     * always come from the caller-verified JWT context.
     */
    fun uploadInbox(file: MultipartFile, folderId: UUID? = null): DocumentUploadResponse {
        requirePermission("client_file:write")
        val userId = callerUserId()
            ?: throw AccessDeniedException("Unauthenticated")
        // §407: a deactivated account holds no access — checked live.
        if (!grantService.isStatusActive(userId)) {
            auditDeny("account:active")
            throw AccessDeniedException("Account is deactivated")
        }
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        // Optional target folder: must be a live FIRM-LEVEL folder
        // (client_file_id IS NULL) in THIS tenant + firm. A foreign folder id
        // finds nothing and is rejected before any bytes touch storage, so an
        // inbox upload can never land in another firm's tree or in a
        // client-file-scoped folder.
        val targetFolderId: UUID? = folderId?.let { fid ->
            val row = jdbc.query(
                """
                SELECT id FROM tenant_common.folders
                WHERE id = :fid AND client_file_id IS NULL
                  AND tenant_id = :tid AND firm_id = :fid2 AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("fid" to fid, "tid" to tenantId, "fid2" to firmId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
                ?: throw NotFoundException("Folder $fid not found in the general inbox")
            row
        }

        // Size gate — same caps Spring enforces on the multipart boundary.
        val maxBytes = multipartProperties.maxFileSize.toBytes()
        val contentLength = file.size
        if (contentLength <= 0L) {
            throw IllegalArgumentException("Uploaded file is empty")
        }
        if (contentLength > maxBytes) {
            throw PayloadTooLargeException(
                "File exceeds the maximum allowed size (${contentLength} > ${maxBytes} bytes)"
            )
        }

        val content = file.inputStream.readBytes()

        // SHA-256 + three-signal file-type gate BEFORE any storage write.
        val sha256 = Sha256.hex(content)
        FileIntegrityValidator.validate(
            prefix = content.take(FileIntegrityValidator.PREFIX_LENGTH).toByteArray(),
            originalFilename = file.originalFilename,
            declaredMime = file.contentType
        )

        // 4. Storage first, tenant + firm scoped. The "inbox" segment is the
        //    firm-level general tray — no client file participates.
        val documentId = UUID.randomUUID()
        val safeName = (file.originalFilename ?: "document").replace(Regex("""[\\/:*?"<>]"""), "_")
        val storageKey = targetFolderId?.let { "$tenantId/$firmId/inbox/$it/$documentId-$safeName" }
            ?: "$tenantId/$firmId/inbox/$documentId-$safeName"
        val mimeType = file.contentType ?: "application/octet-stream"


        val uploadedBy = callerUserId()?.let { UUID.fromString(it) }
        val originalName = (file.originalFilename ?: safeName).take(500)

        // Auto-versioning (§7.4) scoped to the INBOX tray (and, when a folder
        // was chosen, that firm folder): only a client-file-less row with the
        // same original name in this tenant + firm + folder gets
        // version-bumped.
        val existing = jdbc.query(
            """
            SELECT id, version, sha256 FROM tenant_common.files
            WHERE client_file_id IS NULL AND tenant_id = :tid AND firm_id = :fid
              AND original_name = :name AND deleted_at IS NULL
              AND ((:folderId::uuid IS NULL AND folder_id IS NULL) OR folder_id = :folderId)
            ORDER BY uploaded_at DESC LIMIT 1
            """.trimIndent(),
            mapOf(
                "tid" to tenantId, "fid" to firmId, "name" to originalName,
                "folderId" to targetFolderId
            )
        ) { rs, _ ->
            Triple(
                rs.getObject("id", UUID::class.java),
                rs.getInt("version"),
                rs.getString("sha256")
            )
        }.firstOrNull()

        // Firm-wide content de-dup (QA): re-uploading IDENTICAL content under
        // ANY name (client file or general inbox) is refused before a byte
        // reaches storage — no new document or version is created. This is the
        // same semantic the bulk import uses (CONTENT_ALREADY_CAPTURED skip),
        // and it subsumes the same-name re-upload case. A re-upload with the
        // same name but DIFFERENT content still version-bumps below.
        if (firmHasContent(tenantId, firmId, sha256)) {
            throw com.haawks.core.exception.ConflictException("Duplicate file detected – this file already exists.")
        }
        wasabiStorageService.upload(storageKey, content.inputStream(), contentLength, mimeType)
        try {
            txTemplate.execute {
                if (existing != null) {
                    val (prevDocId, prevVersion, _) = existing
                    val newVersion = prevVersion + 1
                    jdbc.update(
                        """
                        UPDATE tenant_common.files
                        SET version = :v, storage_key = :key, mime_type = :mime,
                            size_bytes = :size, sha256 = :sha, is_latest = TRUE,
                            uploaded_by = :by, uploaded_at = NOW()
                        WHERE id = :id AND tenant_id = :tid
                        """.trimIndent(),
                        mapOf(
                            "v" to newVersion, "key" to storageKey, "mime" to mimeType,
                            "size" to contentLength, "sha" to sha256, "by" to uploadedBy,
                            "id" to prevDocId, "tid" to tenantId
                        )
                    )
                    jdbc.update(
                        """
                        INSERT INTO tenant_common.file_versions
                          (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by, change_note)
                        VALUES
                          (:id, :fid2, :version, :filename, :storageKey, :size, :sha, :uploadedBy, 'Re-uploaded')
                        """.trimIndent(),
                        mapOf(
                            "id" to UUID.randomUUID(), "fid2" to prevDocId, "version" to newVersion,
                            "filename" to safeName, "storageKey" to storageKey,
                            "size" to contentLength, "sha" to sha256, "uploadedBy" to uploadedBy
                        )
                    )
                } else {
                    val version = 1
                    jdbc.update(
                        """
                        INSERT INTO tenant_common.files
                          (id, tenant_id, firm_id, client_file_id, folder_id, filename, original_name,
                           mime_type, size_bytes, sha256, storage_key, storage_backend,
                           version, is_latest, uploaded_by, uploaded_at)
                        VALUES
                          (:id, :tid, :fid, :cfid, :folderId, :filename, :originalName,
                           :mime, :size, :sha, :storageKey, 'wasabi',
                           :version, TRUE, :uploadedBy, :uploadedAt)
                        """.trimIndent(),
                        mapOf(
                            "id" to documentId, "tid" to tenantId, "fid" to firmId,
                            "cfid" to null, "folderId" to targetFolderId,
                            "filename" to (safeName.take(500)),
                            "originalName" to originalName,
                            "mime" to mimeType, "size" to contentLength, "sha" to sha256,
                            "storageKey" to storageKey, "version" to version,
                            "uploadedBy" to uploadedBy, "uploadedAt" to java.sql.Timestamp.from(Instant.now())
                        )
                    )
                    jdbc.update(
                        """
                        INSERT INTO tenant_common.file_versions
                          (id, file_id, version, filename, storage_key, size_bytes, sha256, uploaded_by)
                        VALUES
                          (:id, :fid2, :version, :filename, :storageKey, :size, :sha, :uploadedBy)
                        """.trimIndent(),
                        mapOf(
                            "id" to UUID.randomUUID(), "fid2" to documentId, "version" to 1,
                            "filename" to safeName, "storageKey" to storageKey,
                            "size" to contentLength, "sha" to sha256, "uploadedBy" to uploadedBy
                        )
                    )
                }
                null
            }
        } catch (e: Exception) {
            // Compensation: never leave an orphan object with no metadata row.
            try { wasabiStorageService.delete(storageKey) } catch (ignored: Exception) { log.warn("Compensation: failed to delete orphan $storageKey", ignored) }
            throw e
        }

        val finalDocumentId = existing?.first ?: documentId
        val finalVersion = if (existing != null) existing.second + 1 else 1

        try {
            audit.record(
                action = AuditRecorder.Actions.DOCUMENT_UPLOADED,
                resourceType = "file",
                details = mapOf(
                    "document_id" to finalDocumentId.toString(),
                    "client_file_id" to null,
                    "folder_id" to targetFolderId?.toString(),
                    "upload_source" to "inbox",
                    "sha256" to sha256,
                    "size_bytes" to contentLength,
                    "version" to finalVersion,
                    "is_reupload" to (existing != null)
                ),
                actorUserId = callerUserId(),
                resourceId = finalDocumentId.toString()
            )
        } catch (e: Exception) {
            log.warn("audit record failed after inbox upload of $finalDocumentId", e)
        }

        // Capture registration: the inbox variant — NULL client file,
        // 'inbox' source, capture event omits clientFileId (wire contract).
        val captureStatus = registerDocumentCapture(
            documentId = finalDocumentId,
            clientFileId = null,
            clientFileIdParam = "",
            uploadSource = "inbox",
            version = finalVersion,
            originalName = originalName,
            mimeType = mimeType,
            sizeBytes = contentLength,
            sha256 = sha256,
            storageKey = storageKey,
            uploadedBy = uploadedBy,
            tenantId = tenantId,
            firmId = firmId
        )

        return DocumentUploadResponse(
            documentId = finalDocumentId.toString(),
            clientFileId = null,
            originalName = file.originalFilename ?: safeName,
            filename = safeName,
            mimeType = mimeType,
            sizeBytes = contentLength,
            sha256 = sha256,
            storageBackend = "wasabi",
            version = finalVersion,
            uploadedAt = Instant.now(),
            captureStatus = captureStatus
        )
    }

    /**
     * Register a successfully-uploaded document in the capture workflow.
     *
     * This is the Sprint-4 "capture" step — it does NOT do OCR / metadata
     * extraction / AI classification (those are a later pipeline). It:
     *   1. persists a `document_captures` row (PENDING), deduped by the
     *      (document_id, version) unique index so a duplicate registration
     *      is a no-op (ON CONFLICT DO NOTHING);
     *   2. verifies the document record exists AND the stored object is
     *      accessible (Wasabi HEAD object);
     *   3. flips the row to CAPTURED (or FAILED + last_error) and seals a
     *      `document.captured` / `document.capture_failed` event — sealed
     *      only on the PENDING/FAILED → CAPTURED / FAILED transition, so a
     *      duplicate upload never emits a duplicate capture event.
     *
     * It is deliberately side-effect-only and total: any exception is
     * logged and swallowed so the surrounding upload still returns 201. The
     * tenant/firm scoping matches `files` (caller-verified context), so the
     * capture row cannot leak across firms. Returns the resulting status so
     * the API caller can surface it.
     */
    /**
     * Register a capture row. [clientFileId] is NULL for general-inbox
     * uploads (Phase 1, PRD §6.7 Mode A) — in that case [clientFileIdParam]
     * binds the SQL `:cfid` parameter as NULL (via the empty-string →
     * NULL idiom the capture insert already uses for `cid`/`by`), and the
     * denormalised `client_id` lookup is skipped entirely (there is no
     * client file to denormalise from). For a normal client-file upload the
     * two are the same UUID (as string / typed) and [uploadSource] is
     * `"client_file_upload"`; for the inbox they are `""` / `"inbox"` and
     * the DOCUMENT_CAPTURED outbox payload OMITS `clientFileId` so the
     * capture pipeline treats it as "no pre-assigned client — run
     * client matching".
     */
    private fun registerDocumentCapture(
        documentId: UUID,
        clientFileId: UUID?,
        clientFileIdParam: String,
        uploadSource: String,
        version: Int,
        originalName: String,
        mimeType: String?,
        sizeBytes: Long,
        sha256: String,
        storageKey: String,
        uploadedBy: UUID?,
        tenantId: UUID,
        firmId: UUID
    ): String {
        try {
            // The client id is denormalised from the (tenant+firm-scoped)
            // client file so the registry is self-describing for the
            // processing pipeline. Skipped for the inbox (no client file).
            val clientId: UUID? = if (clientFileId != null) jdbc.query(
                """
                SELECT client_id FROM tenant_common.client_files
                WHERE id = :cfid AND tenant_id = :tid AND firm_id = :fid AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("cfid" to clientFileId, "tid" to tenantId, "fid" to firmId)
            ) { rs, _ -> rs.getObject("client_id", UUID::class.java) }.firstOrNull() else null

            // 1. Register as PENDING (deduped by the (document_id, version)
            //    unique index: a re-capture of the same version is a no-op).
            jdbc.update(
                """
                INSERT INTO tenant_common.document_captures
                  (id, tenant_id, firm_id, document_id, client_file_id, client_id, version,
                   original_name, mime_type, size_bytes, sha256, storage_key, storage_backend,
                   uploaded_by, upload_source, status)
                VALUES
                  (gen_random_uuid(), :tid, :fid, :did,
                   CASE WHEN :cfid = '' THEN NULL ELSE :cfid::uuid END,
                   CASE WHEN :cid = '' THEN NULL ELSE :cid::uuid END,
                   :version, :name, :mime, :size, :sha, :key, 'wasabi',
                   CASE WHEN :by = '' THEN NULL ELSE :by::uuid END,
                   '$uploadSource', 'PENDING')
                ON CONFLICT (document_id, version) DO NOTHING
                """.trimIndent(),
                mapOf(
                    "tid" to tenantId, "fid" to firmId, "did" to documentId,
                    "cfid" to clientFileIdParam,
                    "cid" to (clientId?.toString() ?: ""), "version" to version,
                    "name" to originalName, "mime" to mimeType, "size" to sizeBytes, "sha" to sha256,
                    "key" to storageKey, "by" to (uploadedBy?.toString() ?: "")
                )
            )

            // 2. Verify: the document record exists AND the stored object is
            //    accessible. Either missing → FAILED (the capture step could
            //    not confirm the bytes are retrievable).
            val recordExists = jdbc.query(
                """
                SELECT 1 FROM tenant_common.files
                WHERE id = :id AND tenant_id = :tid AND version = :version AND deleted_at IS NULL
                """.trimIndent(),
                mapOf("id" to documentId, "tid" to tenantId, "version" to version)
            ) { _, _ -> 1 }.isNotEmpty()
            val objectAccessible =
                try { wasabiStorageService.exists(storageKey) } catch (e: Exception) {
                    log.warn("capture: storage existence check failed for $storageKey", e)
                    false
                }

            val ok = recordExists && objectAccessible
            val captureEvent = mapOf(
                "document_id" to documentId.toString(),
                // NULL for a general-inbox capture (no pre-assigned client
                // file); the audit map tolerates nulls (Map<String, Any?>).
                "client_file_id" to (clientFileId?.toString()),
                "client_id" to (clientId?.toString() ?: "unknown"),
                "firm_id" to firmId.toString(),
                "tenant_id" to tenantId.toString(),
                "original_name" to originalName,
                "mime_type" to mimeType,
                "size_bytes" to sizeBytes,
                "sha256" to sha256,
                "storage_key" to storageKey,
                "storage_backend" to "wasabi",
                "version" to version,
                "uploaded_by" to (uploadedBy?.toString() ?: "unknown"),
                "upload_source" to uploadSource,
                "record_exists" to recordExists,
                "object_accessible" to objectAccessible
            )

            // 3. Transition. The UPDATE only matches when the row is NOT yet
            //    in the target state, so the event is sealed exactly once per
            //    (document, version) transition — a duplicate capture
            //    (row already CAPTURED) matches 0 rows and seals nothing.
            if (ok) {
                // P0-1: the CAPTURED flip and the outbox enqueue commit
                // TOGETHER (one txTemplate transaction), so the document/event
                // consistency holds: CAPTURED is only ever reported when the
                // event is durably recorded. If the outbox insert fails the
                // whole block rolls back and the capture row stays
                // PENDING-reconcilable. The event is then delivered to Kafka
                // asynchronously by the OutboxDispatcher — no commit→publish
                // window, no event lost between the commit and a direct send.
                val eventId = UUID.randomUUID()
                val capturedAt = Instant.now()
                val transitioned = txTemplate.execute {
                    val n = jdbc.update(
                        """
                        UPDATE tenant_common.document_captures
                        SET status = 'CAPTURED', captured_at = NOW(), last_error = NULL, updated_at = NOW()
                        WHERE document_id = :did AND version = :version
                          AND status <> 'CAPTURED'
                        """.trimIndent(),
                        mapOf("did" to documentId, "version" to version)
                    )
                    if (n > 0) {
                        enqueueCapturedEvent(
                            eventId = eventId,
                            tenantId = tenantId,
                            firmId = firmId,
                            documentId = documentId,
                            clientFileId = clientFileId,
                            version = version,
                            mimeType = mimeType,
                            sizeBytes = sizeBytes,
                            sha256 = sha256,
                            storageKey = storageKey,
                            capturedAt = capturedAt
                        )
                    }
                    n
                }
                if ((transitioned ?: 0) > 0) {
                    audit.record(
                        action = AuditRecorder.Actions.DOCUMENT_CAPTURED,
                        resourceType = "file",
                        details = captureEvent,
                        actorUserId = callerUserId(),
                        resourceId = documentId.toString()
                    )
                }
                return "CAPTURED"
            } else {
                val err = buildString {
                    append("document record missing=").append(recordExists)
                    append(", object accessible=").append(objectAccessible)
                }
                val transitioned = jdbc.update(
                    """
                    UPDATE tenant_common.document_captures
                    SET status = 'FAILED', last_error = :err, captured_at = NULL, updated_at = NOW()
                    WHERE document_id = :did AND version = :version
                      AND status <> 'FAILED'
                    """.trimIndent(),
                    mapOf("did" to documentId, "version" to version, "err" to err)
                )
                if (transitioned > 0) {
                    audit.record(
                        action = AuditRecorder.Actions.DOCUMENT_CAPTURE_FAILED,
                        resourceType = "file",
                        details = captureEvent + ("last_error" to err),
                        actorUserId = callerUserId(),
                        resourceId = documentId.toString()
                    )
                }
                return "FAILED"
            }
        } catch (e: Exception) {
            // Capture registration is best-effort: it must never break the
            // otherwise-successful upload. Log and report PENDING so the
            // pipeline can reconcile later.
            log.warn("capture registration failed for document $documentId v$version", e)
            return "PENDING"
        }
    }

    /**
     * P0-1: durably record the `DOCUMENT_CAPTURED` event for a just-CAPTURED
     * transition, in the SAME transaction as the flip (the caller runs this
     * inside its `txTemplate` block).
     *
     * The payload carries the P0-1 field set. `eventId` is STABLE for this
     * occurrence (generated by the caller, once per transition) and is the
     * idempotency key the capture-service enforces on its jobs;
     * `tenantId`/`firmId` come from the caller-verified server-side context
     * (TenantContext at upload entry + the tenant-scoped capture row) —
     * never from client input. The partial-unique outbox index means a
     * second live event for the same document is impossible (duplicate
     * prevention), and a re-driven PENDING row reuses the queued event.
     *
     * A failure here throws — the surrounding transaction rolls back and
     * the capture row stays PENDING-reconcilable, so CAPTURED is only ever
     * reported when the event is durably recorded (the P0-1 consistency
     * requirement). This differs from the pre-P0-1 "audit is best-effort"
     * posture: the event is the integration contract, not an afterthought.
     */
    private fun enqueueCapturedEvent(
        eventId: UUID,
        tenantId: UUID,
        firmId: UUID,
        documentId: UUID,
        clientFileId: UUID?,
        version: Int,
        mimeType: String?,
        sizeBytes: Long,
        sha256: String,
        storageKey: String,
        capturedAt: Instant
    ) {
        outboxStore.insertDocumentCaptured(
            tenantId = tenantId,
            documentId = documentId,
            // NOTE: the payload is EXACTLY the shared DocumentCapturedEvent
            // field set — any extra key here would surface as a new wire
            // field (the consumer's event class and this producer MUST stay
            // in sync; the canonical type lives in java-shared).
            // `capturedAt` travels as an ISO-8601 STRING: the outbox payload
            // is serialised by the email outbox's jacksonObjectMapper (no
            // JavaTimeModule) into JSONB, so java.time values cannot be
            // stored directly. The dispatcher's parseInstant() converts it
            // back on the way out to Kafka.
            //
            // `clientFileId` is present ONLY for client-file uploads. A
            // general-inbox capture (clientFileId == null) OMITS the key:
            // the dispatcher builds the DocumentCapturedEvent with a null
            // clientFileId, and the capture pipeline treats that as "no
            // pre-assigned client — run client matching" (PRD §6.7 Mode A).
            // A null-valued key would serialize to JSON null and be
            // indistinguishable from an empty id on the wire, so omission
            // is the explicit contract.
            payload = buildMap {
                put("eventId", eventId.toString())
                put("eventType", "DOCUMENT_CAPTURED")
                put("tenantId", tenantId.toString())
                put("firmId", firmId.toString())
                put("documentId", documentId.toString())
                clientFileId?.let { put("clientFileId", it.toString()) }
                put("storageKey", storageKey)
                put("sha256", sha256)
                put("contentType", mimeType)
                put("fileSize", sizeBytes)
                put("capturedAt", capturedAt.toString())
            }
        )
    }

    /**
     * Stream the LATEST document under a client file back to the caller.
     * Returns the metadata + live storage stream; the controller sets the
     * Content-Disposition / Content-Type headers and closes the stream.
     */
    fun downloadDocument(id: UUID): DocumentDownload {
        requirePermission("client_file:download")
        requireFileAccess(id, "download")
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)

        val latest = jdbc.query(
            """
            SELECT f.id, f.original_name, f.mime_type, f.size_bytes, f.sha256, f.storage_key, f.version
            FROM tenant_common.files f
            WHERE f.client_file_id = :cfid AND f.tenant_id = :tid AND f.is_latest = TRUE
              AND f.deleted_at IS NULL
            ORDER BY f.uploaded_at DESC
            LIMIT 1
            """.trimIndent(),
            mapOf("cfid" to id, "tid" to tenantId)
        ) { rs, _ ->
            mapOf(
                "documentId" to rs.getObject("id", UUID::class.java).toString(),
                "originalName" to rs.getString("original_name"),
                "mimeType" to rs.getString("mime_type"),
                "sha256" to rs.getString("sha256"),
                "sizeBytes" to rs.getLong("size_bytes"),
                "storageKey" to rs.getString("storage_key"),
                "version" to rs.getInt("version")
            )
        }.firstOrNull() ?: throw NotFoundException("No downloadable document in client file $id yet")

        val rawStream = wasabiStorageService.download(latest["storageKey"] as String)
        // Integrity gate: verify the stored object's bytes against the
        // checksum recorded at upload time (per-version checksum on the row).
        val bytes = rawStream.use { it.readAllBytes() }
        Sha256.verify(bytes, latest["sha256"] as String?, "client file $id latest document")
        try {
            audit.record(
                action = AuditRecorder.Actions.DOCUMENT_DOWNLOADED,
                resourceType = "file",
                details = mapOf(
                    "document_id" to latest["documentId"],
                    "client_file_id" to id.toString(),
                    "version" to (latest["version"] as Int)
                ),
                actorUserId = callerUserId(),
                resourceId = latest["documentId"] as String
            )
        } catch (e: Exception) {
            log.warn("audit record failed after download of ${latest["documentId"]}", e)
        }

        return DocumentDownload(
            documentId = latest["documentId"] as String,
            clientFileId = id.toString(),
            originalName = latest["originalName"] as String,
            mimeType = latest["mimeType"] as String?,
            sizeBytes = latest["sizeBytes"] as Long,
            version = latest["version"] as Int,
            contentStream = bytes.inputStream()
        )
    }

    @Transactional(readOnly = true)
    fun export(id: UUID): Map<String, Any?> {
        requirePermission("client_file:export")
        requireFileAccess(id, "read")
        val pack = evidenceExportService.generateEvidencePack(id.toString(), null, null, null)
        return mapOf(
            "exportId" to pack.exportId,
            "clientFileId" to id.toString(),
            "generatedAt" to pack.generatedAt,
            "fileCount" to pack.files.size,
            "auditChain" to mapOf(
                "totalEvents" to pack.auditChain.totalEvents,
                "chainOk" to pack.auditChain.chainOk
            )
        )
    }
}
