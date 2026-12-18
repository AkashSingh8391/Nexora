package com.haawks.core.service

import com.haawks.core.dto.CreateShareLinkRequest
import com.haawks.core.dto.ShareLinkAccessLog
import com.haawks.core.dto.ShareLinkAccessResult
import com.haawks.core.dto.ShareLinkResponse
import com.haawks.core.exception.AccessDeniedException
import com.haawks.core.exception.NotFoundException
import com.haawks.core.storage.WasabiStorageService
import com.haawks.shared.tenant.TenantContext
import org.mindrot.jbcrypt.BCrypt
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import java.io.InputStream
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Sprint 3 — shared links (§10): generate/revoke controlled external links on
 * a client file's latest document, with expiry + optional password +
 * max-downloads, and external access without an account.
 *
 * Two access surfaces:
 *  - Authenticated (role `share_link:create` + an object-level grant on the
 *    client file): [create], [list], [revoke], [accessLogs] — the link's owner
 *    manages it.
 *  - Public (tenant-less, no JWT): [resolveForExternal], which follows the
 *    link token, verifies the optional bcrypt password, streams the document,
 *    and bumps the download counter via the V26 DEFINER functions. The
 *    `share_link_access` row (analytics) is written by
 *    `share_link_record_download`; the DEFINER path is the ONLY untenanted
 *    read/write of the RLS-scoped link tables.
 */
@Service
class ShareLinkService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val grantService: ClientFileGrantService,
    private val wasabi: WasabiStorageService,
    private val audit: AuditRecorder
) {

    private val log = LoggerFactory.getLogger(ShareLinkService::class.java)
    private val random = SecureRandom()
    private val tokenCharset = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789" // no 0/O,1/l/I

    // ── Authenticated helpers (mirror ClientFileService) ──────────────────────

    private fun callerUserId(): String? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.request?.getAttribute("X-User-ID") as? String

    private fun callerPermissions(): String =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.request?.getAttribute("X-Role-Permissions") as? String ?: "[]"

    private fun hasPermission(required: String): Boolean {
        val perms = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper().run {
            try {
                readValue(
                    callerPermissions(),
                    jacksonObjectMapperTypeList()
                ) as List<String>
            } catch (e: Exception) { emptyList() }
        }
        return perms.contains("*") || perms.contains(required)
    }

    private fun jacksonObjectMapperTypeList() =
        com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
            .typeFactory.constructCollectionType(List::class.java, String::class.java)

    private fun requireActiveAccount() {
        val userId = callerUserId() ?: throw AccessDeniedException("Unauthenticated")
        if (!grantService.isStatusActive(userId)) throw AccessDeniedException("Account is deactivated")
    }

    private fun loadDocument(docId: UUID): Map<String, Any> {
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        return jdbc.query(
            """
            SELECT f.id, f.original_name, f.mime_type, f.size_bytes, f.sha256,
                   f.storage_key, f.storage_backend, f.version, f.client_file_id, f.folder_id,
                   f.deleted_at, f.is_latest
            FROM tenant_common.files f
            WHERE f.id = :id AND f.tenant_id = :tid AND f.deleted_at IS NULL
            """.trimIndent(),
            mapOf("id" to docId, "tid" to tenantId)
        ) { rs, _ ->
            mapOf(
                "id" to rs.getObject("id", UUID::class.java),
                "original_name" to rs.getString("original_name"),
                "mime_type" to rs.getString("mime_type"),
                "size_bytes" to rs.getLong("size_bytes"),
                "sha256" to rs.getString("sha256"),
                "storage_key" to rs.getString("storage_key"),
                "version" to rs.getInt("version"),
                "client_file_id" to rs.getObject("client_file_id", UUID::class.java),
                "folder_id" to rs.getObject("folder_id", UUID::class.java),
                "is_latest" to rs.getBoolean("is_latest")
            )
        }.firstOrNull() ?: throw NotFoundException("Document not found")
    }

    // ── Create ────────────────────────────────────────────────────────────────

    @Transactional
    fun create(clientFileId: UUID, request: CreateShareLinkRequest): ShareLinkResponse {
        requireActiveAccount()
        if (!hasPermission("share_link:create")) {
            throw AccessDeniedException("Missing permission: share_link:create")
        }
        val userId = callerUserId()!!
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)

        // Object-level gate: the caller must be able to WRITE to this client
        // file (or hold the "*" wildcard) — the same tier as document upload.
        val bypass = callerPermissions().let { perms ->
            try {
                (com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
                    .readValue(perms, jacksonObjectMapperTypeList()) as List<String>).contains("*")
            } catch (e: Exception) { false }
        }
        if (!bypass && !grantService.hasAccess(userId, clientFileId.toString(), "write")) {
            throw AccessDeniedException("No write grant on this client file")
        }

        // Resolve the link target. Legacy behaviour: the client file's LATEST
        // document. V28 scope=DOCUMENT + documentId: a specific document.
        // scope=FOLDER: the folder (file_id stays NULL; the resolver lists the
        // folder's live documents). FOLDER scope requires a folder that belongs
        // to this client file.
        val scope = request.scope.uppercase()
        val isFolder = scope == "FOLDER"
        val targetFolder: UUID? = if (isFolder) {
            val fid = request.folderId?.let { UUID.fromString(it) }
                ?: throw IllegalArgumentException("folderId is required for FOLDER scope")
            val exists = jdbc.query(
                "SELECT id FROM tenant_common.folders WHERE id = :id AND tenant_id = :tid AND client_file_id = :cfid AND deleted_at IS NULL",
                mapOf("id" to fid, "tid" to tenantId, "cfid" to clientFileId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
                ?: throw NotFoundException("Folder not found in this client file")
            fid
        } else {
            null
        }

        val doc: UUID = if (isFolder) {
            // Folder links point at the folder, not a single file.
            UUID(0, 0)
        } else if (request.documentId != null) {
            val specific = request.documentId.let { UUID.fromString(it) }
            val ok = jdbc.query(
                "SELECT id FROM tenant_common.files WHERE id = :id AND tenant_id = :tid AND client_file_id = :cfid AND deleted_at IS NULL",
                mapOf("id" to specific, "tid" to tenantId, "cfid" to clientFileId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
                ?: throw NotFoundException("Document not found in this client file")
            specific
        } else {
            jdbc.query(
                """
                SELECT id FROM tenant_common.files
                WHERE client_file_id = :cfid AND tenant_id = :tid
                  AND deleted_at IS NULL AND is_latest = TRUE
                ORDER BY uploaded_at DESC LIMIT 1
                """.trimIndent(),
                mapOf("cfid" to clientFileId, "tid" to tenantId)
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }.firstOrNull()
                ?: throw NotFoundException("No downloadable document in this client file yet")
        }

        val access = if (request.access.equals("VIEW", true)) "VIEW" else "DOWNLOAD"

        // Firm ceiling on expiry. The column is smallint; `getObject(…, Number)`
        // can't convert int2 via Spring's type-conversion bridge, so read it as
        // an int with an explicit null check instead.
        val maxExpiryDays = jdbc.query(
            "SELECT share_link_max_expiry_days FROM tenant_common.firms WHERE id = :fid",
            mapOf("fid" to firmId)
        ) { rs, _ ->
            val v = rs.getInt("share_link_max_expiry_days")
            if (rs.wasNull()) null else v
        }.firstOrNull()

        var expiresAt: Instant? = request.expiresAt?.let { Instant.parse(it) }
        if (expiresAt != null) {
            val ceil = Instant.now().plus((maxExpiryDays ?: 30).toLong(), ChronoUnit.DAYS)
            if (expiresAt.isAfter(ceil)) {
                expiresAt = ceil
            }
        }

        val passwordHash = request.password?.let { BCrypt.hashpw(it, BCrypt.gensalt(10)) }

        val token = request.token?.takeIf { it.isNotBlank() }
        ?: String(CharArray(32) { tokenCharset[random.nextInt(tokenCharset.length)] })

        val id = UUID.randomUUID()
        // FOLDER scope: file_id stays NULL, folder_id is set; the resolver
        // (V28 share_link_resolve) lists the folder's live documents.
        val fileIdToStore: UUID? = if (isFolder) null else doc
        val folderIdToStore: UUID? = targetFolder
        jdbc.update(
            """
            INSERT INTO tenant_common.share_links
              (id, tenant_id, firm_id, file_id, folder_id, token, password_hash, expires_at,
               max_downloads, access_kind, created_by, scope, watermark)
            VALUES (:id, :tid, :fid, :fileId, :folderId, :token, :pw, :expiresAt, :maxDl, :access, :createdBy, :scope, :watermark)
            """.trimIndent(),
            mapOf(
                "id" to id, "tid" to tenantId, "fid" to firmId,
                "fileId" to fileIdToStore, "folderId" to folderIdToStore,
                "token" to token, "pw" to passwordHash,
                "expiresAt" to expiresAt?.let { java.sql.Timestamp.from(it) },
                "maxDl" to request.maxDownloads,
                "access" to access,
                "createdBy" to UUID.fromString(userId),
                "scope" to scope,
                "watermark" to request.watermark
            )
        )

        audit.record(
            action = AuditRecorder.Actions.SHARE_LINK_CREATED,
            resourceType = "share_link",
            details = mapOf(
                "share_link_id" to id.toString(),
                "client_file_id" to clientFileId.toString(),
                "scope" to scope,
                "document_id" to (if (isFolder) null else doc.toString()),
                "folder_id" to folderIdToStore?.toString(),
                "access" to access,
                "max_downloads" to request.maxDownloads,
                "watermark" to request.watermark
            ),
            actorUserId = userId,
            resourceId = id.toString()
        )

        val baseUrl = System.getenv("HAAKWS_APP_BASE_URL") ?: "http://localhost:5173"
        return ShareLinkResponse(
            id = id.toString(),
            clientFileId = clientFileId.toString(),
            documentId = if (isFolder) null else doc.toString(),
            token = token,
            url = "$baseUrl/share/$token",
            access = access,
            expiresAt = expiresAt?.toString(),
            hasPassword = passwordHash != null,
            maxDownloads = request.maxDownloads,
            downloadCount = 0,
            createdBy = userId,
            createdAt = Instant.now().toString(),
            revoked = false,
            scope = scope,
            folderId = folderIdToStore?.toString(),
            watermark = request.watermark
        )
    }

    // ── List / revoke ─────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    fun list(clientFileId: UUID): List<ShareLinkResponse> {
        requireActiveAccount()
        if (!hasPermission("share_link:create")) {
            throw AccessDeniedException("Missing permission: share_link:create")
        }
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val firmId = UUID.fromString(TenantContext.firmId()!!)
        val baseUrl = System.getenv("HAAKWS_APP_BASE_URL") ?: "http://localhost:5173"
        return jdbc.query(
            """
            SELECT sl.id, sl.token, sl.access_kind, sl.password_hash, sl.expires_at,
                   sl.max_downloads, sl.download_count, sl.created_by, sl.created_at,
                   sl.revoked_at, sl.file_id, sl.folder_id, sl.scope, sl.watermark
            FROM tenant_common.share_links sl
            WHERE sl.tenant_id = :tid AND sl.firm_id = :fid
              AND (
                -- DOCUMENT scope: the link's target document belongs to this
                -- client file.
                sl.file_id IN
                  (SELECT id FROM tenant_common.files
                   WHERE client_file_id = :cfid AND tenant_id = :tid)
                -- FOLDER scope (V28): file_id is NULL; the link's folder does.
                OR sl.folder_id IN
                  (SELECT id FROM tenant_common.folders
                   WHERE client_file_id = :cfid AND tenant_id = :tid AND deleted_at IS NULL)
              )
            ORDER BY sl.created_at DESC
            """.trimIndent(),
            mapOf("tid" to tenantId, "fid" to firmId, "cfid" to clientFileId)
        ) { rs, _ ->
            ShareLinkResponse(
                id = rs.getObject("id", UUID::class.java).toString(),
                clientFileId = clientFileId.toString(),
                documentId = rs.getObject("file_id", UUID::class.java)?.toString(),
                token = rs.getString("token"),
                url = "$baseUrl/share/${rs.getString("token")}",
                access = rs.getString("access_kind") ?: "DOWNLOAD",
                expiresAt = rs.getTimestamp("expires_at")?.toInstant()?.toString(),
                hasPassword = rs.getString("password_hash") != null,
                // `max_downloads` is a nullable int4; `getObject(…, Number)` can't
                // bridge int4→Number via Spring's converter, so read with an
                // explicit null check (returns null when no download cap).
                maxDownloads = (run {
                    val v = rs.getInt("max_downloads")
                    if (rs.wasNull()) null else v
                }),
                downloadCount = rs.getInt("download_count"),
                createdBy = rs.getObject("created_by", UUID::class.java)?.toString(),
                createdAt = rs.getTimestamp("created_at").toInstant().toString(),
                revoked = rs.getTimestamp("revoked_at") != null,
                scope = rs.getString("scope") ?: "DOCUMENT",
                folderId = rs.getObject("folder_id", UUID::class.java)?.toString(),
                // `watermark` is a nullable bool; a two-arg getObject(Boolean)
                // isn't supported by the PG driver (same int4 caveat as
                // max_downloads) — read with an explicit null check.
                watermark = (run {
                    val v = rs.getBoolean("watermark")
                    if (rs.wasNull()) null else v
                })
            )
        }
    }

    @Transactional
    fun revoke(shareLinkId: UUID): ShareLinkResponse {
        requireActiveAccount()
        if (!hasPermission("share_link:manage")) {
            throw AccessDeniedException("Missing permission: share_link:manage")
        }
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        val rows = jdbc.update(
            """
            UPDATE tenant_common.share_links
            SET revoked_at = NOW()
            WHERE id = :id AND tenant_id = :tid AND revoked_at IS NULL
            """.trimIndent(),
            mapOf("id" to shareLinkId, "tid" to tenantId)
        )
        if (rows == 0) throw NotFoundException("Share link not found or already revoked")
        audit.record(
            action = AuditRecorder.Actions.SHARE_LINK_REVOKED,
            resourceType = "share_link",
            details = mapOf("share_link_id" to shareLinkId.toString()),
            actorUserId = callerUserId(),
            resourceId = shareLinkId.toString()
        )
        val link = jdbc.query(
            """
            SELECT token, access_kind, expires_at, max_downloads, download_count,
                   created_by, created_at, file_id
            FROM tenant_common.share_links WHERE id = :id AND tenant_id = :tid
            """.trimIndent(),
            mapOf("id" to shareLinkId, "tid" to tenantId)
        ) { rs, _ ->
            ShareLinkResponse(
                id = shareLinkId.toString(),
                clientFileId = "",
                documentId = rs.getObject("file_id", UUID::class.java)?.toString(),
                token = rs.getString("token"),
                url = "",
                access = rs.getString("access_kind") ?: "DOWNLOAD",
                expiresAt = rs.getTimestamp("expires_at")?.toInstant()?.toString(),
                hasPassword = false,
                // `max_downloads` is a nullable int4; `getObject(…, Number)` can't
                // bridge int4→Number via Spring's converter, so read with an
                // explicit null check (returns null when no download cap).
                maxDownloads = (run {
                    val v = rs.getInt("max_downloads")
                    if (rs.wasNull()) null else v
                }),
                downloadCount = rs.getInt("download_count"),
                createdBy = rs.getObject("created_by", UUID::class.java)?.toString(),
                createdAt = rs.getTimestamp("created_at").toInstant().toString(),
                revoked = true
            )
        }.first()
        return link
    }

    @Transactional(readOnly = true)
    fun accessLogs(shareLinkId: UUID): List<ShareLinkAccessLog> {
        requireActiveAccount()
        if (!hasPermission("share_link:manage")) {
            throw AccessDeniedException("Missing permission: share_link:manage")
        }
        val tenantId = UUID.fromString(TenantContext.tenantId()!!)
        return jdbc.query(
            """
            SELECT id, external_label, is_preview_bot, access_kind, download_count, accessed_at
            FROM tenant_common.share_link_access
            WHERE share_link_id = :id AND tenant_id = :tid
            ORDER BY accessed_at DESC
            """.trimIndent(),
            mapOf("id" to shareLinkId, "tid" to tenantId)
        ) { rs, _ ->
            ShareLinkAccessLog(
                id = rs.getString("id"),
                externalLabel = rs.getString("external_label"),
                isPreviewBot = rs.getBoolean("is_preview_bot"),
                accessKind = rs.getString("access_kind"),
                downloadCount = rs.getInt("download_count"),
                accessedAt = rs.getTimestamp("accessed_at").toInstant().toString()
            )
        }
    }

    // ── Public (tenant-less) external access ─────────────────────────────────

    internal data class ResolvedLink(
        val linkId: UUID, val tenantId: UUID, val firmId: UUID, val documentId: UUID?,
        val hasPassword: Boolean, val passwordHash: String?,
        val originalName: String?, val mimeType: String?, val sizeBytes: Long,
        val sha256: String?, val storageKey: String?, val version: Int,
        val clientFileId: UUID?, val folderId: UUID?, val watermarkEnabled: Boolean,
        val accessKind: String, val scope: String
    )

    /** Resolve all rows for a link token. DOCUMENT scope returns exactly one
     *  row (or zero when the document is missing/gone); FOLDER scope returns
     *  one row per live document in the folder. */
    private fun resolveRows(token: String): List<ResolvedLink> {
        return jdbc.query(
            "SELECT * FROM tenant_common.share_link_resolve(:token)",
            mapOf("token" to token)
        ) { rs, _ ->
            ResolvedLink(
                linkId = rs.getObject("share_link_id", UUID::class.java),
                tenantId = rs.getObject("tenant_id", UUID::class.java),
                firmId = rs.getObject("firm_id", UUID::class.java),
                documentId = rs.getObject("document_id", UUID::class.java),
                hasPassword = rs.getBoolean("has_password"),
                passwordHash = rs.getString("password_hash"),
                originalName = rs.getString("original_name"),
                mimeType = rs.getString("mime_type"),
                sizeBytes = rs.getLong("size_bytes"),
                sha256 = rs.getString("sha256"),
                storageKey = rs.getString("storage_key"),
                version = rs.getInt("version"),
                clientFileId = rs.getObject("client_file_id", UUID::class.java),
                folderId = rs.getObject("folder_id", UUID::class.java),
                watermarkEnabled = rs.getBoolean("watermark_enabled"),
                accessKind = rs.getString("access_kind") ?: "DOWNLOAD",
                scope = rs.getString("scope") ?: "DOCUMENT"
            )
        }
    }

    private fun resolveLink(token: String, password: String?): ResolvedLink {
        val rows = resolveRows(token)
        val link = rows.firstOrNull()

        // Unknown / revoked / expired / over-max-downloads → generic 404.
        if (link == null) {
            throw NotFoundException("Share link not found or no longer available")
        }

        // Optional password: verified in Java (Postgres has no native
        // bcrypt). A wrong password yields a GENERIC 403 so it does not
        // confirm that a password is set on the link.
        if (link.hasPassword) {
            val ok = password != null && link.passwordHash != null &&
                BCrypt.checkpw(password, link.passwordHash)
            if (!ok) throw AccessDeniedException("Invalid share link password")
        }

        return link
    }

    /** VIEW: metadata only (no bytes) — the shared-view page's payload. */
    fun externalInfo(token: String, password: String?): ShareLinkAccessResult {
        val rows = resolveRows(token)
        val first = rows.firstOrNull()
            ?: throw NotFoundException("Share link not found or no longer available")
        checkPassword(first, password)

        // FOLDER scope: the payload is the folder's live document listing
        // (one entry per document); each entry is itself a valid download.
        if (first.scope == "FOLDER") {
            val fid = first.folderId
            val folderName = fid?.let {
                jdbc.query(
                    "SELECT name FROM tenant_common.folders WHERE id = :fid AND tenant_id = :tid",
                    mapOf("fid" to it, "tid" to first.tenantId)
                ) { rs, _ -> rs.getString("name") }.firstOrNull()
            }
            val docs = rows.filter { it.documentId != null && !it.storageKey.isNullOrBlank() }
                .map { toAccessResult(it) }
            return ShareLinkAccessResult(
                documentId = "",
                originalName = folderName ?: "Folder",
                mimeType = null,
                sizeBytes = docs.sumOf { it.sizeBytes },
                sha256 = null,
                version = 0,
                watermarkEnabled = first.watermarkEnabled,
                clientFileId = first.clientFileId?.toString() ?: "",
                scope = "FOLDER",
                folderId = fid?.toString(),
                folderName = folderName,
                documents = docs,
                accessKind = first.accessKind
            )
        }

        return toAccessResult(first)
    }

    private fun checkPassword(link: ResolvedLink, password: String?) {
        // Optional password: verified in Java (Postgres has no native bcrypt).
        // A wrong password yields a GENERIC 403 so it does not confirm that a
        // password is set on the link.
        if (link.hasPassword) {
            val ok = password != null && link.passwordHash != null &&
                BCrypt.checkpw(password, link.passwordHash)
            if (!ok) throw AccessDeniedException("Invalid share link password")
        }
    }

    private fun toAccessResult(link: ResolvedLink): ShareLinkAccessResult =
        ShareLinkAccessResult(
            documentId = link.documentId?.toString() ?: "",
            originalName = link.originalName ?: "document",
            mimeType = link.mimeType,
            sizeBytes = link.sizeBytes,
            sha256 = link.sha256,
            version = link.version,
            watermarkEnabled = link.watermarkEnabled,
            clientFileId = link.clientFileId?.toString() ?: "",
            scope = link.scope,
            accessKind = link.accessKind
        )

    /** The byte payload of a shared document + its metadata. The caller
     *  closes [stream]. */
    data class ExternalDownload(
        val metadata: ShareLinkAccessResult,
        val stream: InputStream
    )

    /** DOWNLOAD/preview: the bytes + content headers; the counter is bumped
     *  once the stream opens (the V26 DEFINER function is the only
     *  untenanted write path to the RLS-scoped link tables). The caller
     *  closes [stream].
     *
     *  [mode] distinguishes the two consumers of the bytes endpoint:
     *   - true  = in-page PREVIEW (the shared-view page's <iframe>/<img>/
     *     <video>). For a VIEW-only link this is the ONLY permitted use —
     *     the recipient may look at the document but not take a copy.
     *   - false = real DOWNLOAD (save-to-disk). A VIEW-only link refuses
     *     this with 403: before this guard, "View only" was cosmetic and
     *     the download still streamed the bytes. */
    fun externalDownload(
        token: String,
        password: String?,
        targetDocumentId: UUID? = null,
        mode: Boolean = false
    ): ExternalDownload {
        val rows = resolveRows(token)
        // A DOCUMENT link resolves to exactly one row; a FOLDER link resolves
        // to one row per live document. When [targetDocumentId] is given
        // (FOLDER-scope download of one listed document) it must be one of the
        // link's rows — a foreign id yields the generic 404, not another
        // firm's bytes.
        val candidates = rows.filter { it.documentId != null && !it.storageKey.isNullOrBlank() }
        val link = when (targetDocumentId) {
            null -> candidates.firstOrNull()
                ?: rows.firstOrNull()
            else -> candidates.firstOrNull { it.documentId == targetDocumentId }
        }
            ?: throw NotFoundException("Share link not found or no longer available")
        checkPassword(link, password)
        // Access-kind enforcement (recipient permission set at link creation):
        // a VIEW link only ever serves in-page previews; a DOWNLOAD-mode
        // fetch against it is refused so "View only" can't be bypassed by
        // hitting the endpoint directly.
        if (link.accessKind.equals("VIEW", true) && !mode) {
            throw AccessDeniedException("This share link is view-only")
        }
        val key = link.storageKey ?: throw NotFoundException("Document has no stored bytes")
        val rawStream = wasabi.download(key)
        // Integrity gate: the external recipient must never receive a corrupt
        // object — verify the bytes against the per-version checksum stored on
        // the document row before the stream is handed to the controller.
        val bytes = rawStream.use { it.readAllBytes() }
        com.haawks.core.storage.Sha256.verify(
            bytes, link.sha256, "shared document ${link.documentId} v${link.version}"
        )

        // share_link_record_download RETURNS INTEGER, so a plain update() would
        // fail ("a result was returned when none was expected") — consume the
        // single result row with query() instead (same pattern as the outbox
        // finish_outbox_event call in OutboxEventStore). The analytics row
        // records the link's own access kind (its CHECK constraint admits
        // 'VIEW'/'DOWNLOAD' only — a preview is still a VIEW access).
        jdbc.query(
            "SELECT tenant_common.share_link_record_download(:link, :tenant, :firm, :kind)",
            mapOf(
                "link" to link.linkId, "tenant" to link.tenantId,
                "firm" to link.firmId, "kind" to link.accessKind
            )
        ) { rs, _ -> /* consume the returned download count row */ }

        val metadata = toAccessResult(link)
        return ExternalDownload(metadata, bytes.inputStream())
    }
}
