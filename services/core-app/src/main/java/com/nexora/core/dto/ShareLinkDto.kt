package com.nexora.core.dto

/**
 * Sprint 3 — share links (§10).
 *
 * `POST /client-files/{clientFileId}/share-links` (role permission
 * `share_link:create` + an object-level grant). The link points at the
 * client file's LATEST document — the same document `GET .../files/download`
 * serves — so an external visitor without an account can view/download it
 * until the link is revoked, expires, or its max-download count is used up.
 */
data class CreateShareLinkRequest(
    /**
     * Optional. When omitted/blank the service generates a server-side
     * cryptographically-random token (SecureRandom, unambiguous 32-char
     * charset) — the web client never supplies one. When a value IS sent it
     * must still pass the format guard below.
     */
    val token: String? = null,
    /** VIEW (open in-app-style view) or DOWNLOAD (fetch the bytes). */
    val access: String = "DOWNLOAD",
    /** ISO-8601 timestamp; null = the firm's default ceiling (no expiry). */
    val expiresAt: String? = null,
    val password: String? = null,
    val maxDownloads: Int? = null,
    /** 'DOCUMENT' (default, current behaviour) or 'FOLDER' (§10 v2). */
    val scope: String = "DOCUMENT",
    /** Share a SPECIFIC document (its latest bytes). Absent = the client
     *  file's latest document (unchanged legacy behaviour). */
    val documentId: String? = null,
    /** FOLDER scope: share every live document in this folder. Required
     *  when scope=FOLDER; must belong to the client file in the path. */
    val folderId: String? = null,
    /** Per-link watermark override (dynamic viewer-identity + timestamp
     *  overlay on the shared view). null = inherit the firm's
     *  share_watermark_enabled setting. Payment-lock (Sprint 9) remains
     *  untouched: this flag only drives the viewer overlay, never billing. */
    val watermark: Boolean? = null
) {
    init {
        require(access.equals("VIEW", true) || access.equals("DOWNLOAD", true)) {
            "access must be VIEW or DOWNLOAD"
        }
        require(scope.equals("DOCUMENT", true) || scope.equals("FOLDER", true)) {
            "scope must be DOCUMENT or FOLDER"
        }
        // 6–64 chars, URL-safe. (The DB column is VARCHAR(64).) A blank/
        // whitespace token is treated as "not supplied" — the service
        // generates one — so only a non-blank value is format-checked.
        token?.takeIf { it.isNotBlank() }?.let {
            require(it.length in 6..64 && it.matches(Regex("[A-Za-z0-9_-]{6,64}"))) {
                "token must be 6-64 URL-safe characters"
            }
        }
    }
}

data class ShareLinkResponse(
    val id: String,
    val clientFileId: String,
    val documentId: String?,
    val token: String,
    val url: String,
    val access: String,
    val expiresAt: String?,
    val hasPassword: Boolean,
    val maxDownloads: Int?,
    val downloadCount: Int,
    val createdBy: String?,
    val createdAt: String,
    val revoked: Boolean,
    /** 'DOCUMENT' or 'FOLDER' (V28; legacy links read back as DOCUMENT). */
    val scope: String? = null,
    /** The shared folder (FOLDER scope); null for document links. */
    val folderId: String? = null,
    /** Per-link watermark override; null = inherit the firm setting. */
    val watermark: Boolean? = null
)

/** Public (tenant-less) share-link access result. */
data class ShareLinkAccessResult(
    val documentId: String,
    val originalName: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val sha256: String?,
    val version: Int,
    val watermarkEnabled: Boolean,
    val clientFileId: String,
    /** 'DOCUMENT' or 'FOLDER'. DOCUMENT links keep the legacy single-doc
     *  shape; FOLDER links additionally carry [folderName] + [documents]. */
    val scope: String? = null,
    val folderId: String? = null,
    val folderName: String? = null,
    val documents: List<ShareLinkAccessResult>? = null,
    /** Recipient permission: 'VIEW' (preview only, no download) or 'DOWNLOAD'.
     *  Exposed to the shared-view page so it can render the correct affordance
     *  and hide the download action on view-only links. */
    val accessKind: String? = null
)

data class ShareLinkAccessLog(
    val id: String,
    val externalLabel: String?,
    val isPreviewBot: Boolean,
    val accessKind: String,
    val downloadCount: Int,
    val accessedAt: String
)
