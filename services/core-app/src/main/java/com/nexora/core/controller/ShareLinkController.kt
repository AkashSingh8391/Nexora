package com.nexora.core.controller

import com.nexora.core.dto.CreateShareLinkRequest
import com.nexora.core.dto.ShareLinkAccessLog
import com.nexora.core.dto.ShareLinkAccessResult
import com.nexora.core.dto.ShareLinkResponse
import com.nexora.core.service.ShareLinkService
import jakarta.validation.Valid
import org.springframework.core.io.InputStreamResource
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Sprint 3 — shared links (§10).
 *
 * Authenticated management (owner of the link's client file):
 *   POST   /client-files/{id}/share-links        — create
 *   GET    /client-files/{id}/share-links         — list
 *   DELETE /client-files/{id}/share-links/{slId}  — revoke
 *   GET    /client-files/{id}/share-links/{slId}/access-logs — analytics
 *
 * Public, tenant-less external access (no JWT):
 *   GET /api/share/{token}      — view metadata (or download bytes when
 *                                  ?download=1), password via
 *                                  ?password=… — a wrong password returns a
 *                                  generic 403 so it does not confirm that
 *                                  a password is set.
 *
 * The public route is allowed through AuthInterceptor (URI prefix) and
 * deliberately carries no tenant context: the V26 DEFINER resolver is the
 * only untenanted read of the RLS-scoped `share_links` table.
 */
@RestController
@RequestMapping("/api")
class ShareLinkController(private val service: ShareLinkService) {

    // ── Public external access (no auth) ─────────────────────────────────────

    @GetMapping("/share/{token}")
    fun external(
        @PathVariable token: String,
        @RequestParam(required = false) password: String?,
        @RequestParam(defaultValue = "false") download: Boolean,
        @RequestParam(defaultValue = "false") preview: Boolean,
        @RequestParam(required = false) documentId: String?,
        @RequestHeader(value = "User-Agent", required = false) userAgent: String?
    ): ResponseEntity<*> {
        if (download) {
            // §10 v2: a FOLDER-scope link lists its documents; each one is a
            // valid download via ?documentId=…. A DOCUMENT-scope link ignores
            // the parameter (there is only one target). [preview] marks the
            // in-page view fetch: for a VIEW-only link that is the only
            // permitted bytes request (a plain download of a VIEW link → 403).
            val targetDoc = documentId?.let { UUID.fromString(it) }
            val dl = service.externalDownload(token, password, targetDoc, mode = preview)
            val resource = InputStreamResource(dl.stream)
            val headers = HttpHeaders().apply {
                // Preview bytes are meant to render inside the shared-view
                // page (iframe/img/video), not to save to disk — inline
                // disposition. A real download keeps attachment.
                setContentDisposition(
                    if (preview) {
                        ContentDisposition.inline().filename(dl.metadata.originalName).build()
                    } else {
                        ContentDisposition.attachment().filename(dl.metadata.originalName).build()
                    }
                )
                dl.metadata.mimeType?.let { contentType = MediaType.parseMediaType(it) }
                if (dl.metadata.sizeBytes > 0L) contentLength = dl.metadata.sizeBytes
                if (dl.metadata.watermarkEnabled) {
                    // §10 policy-gated watermark flag; the shared-view UI renders it.
                    set("X-Share-Watermark", "true")
                }
            }
            return ResponseEntity.ok().headers(headers).body(resource)
        }
        val info = service.externalInfo(token, password)
        return ResponseEntity.ok(info)
    }

    // ── Authenticated management ────────────────────────────────────────────

    @PostMapping("/v1/client-files/{id}/share-links")
    @com.nexora.core.api.middleware.RequirePermission("share_link:create")
    fun create(
        @PathVariable id: UUID,
        @Valid @RequestBody request: CreateShareLinkRequest
    ): ResponseEntity<ShareLinkResponse> {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(id, request))
    }

    @GetMapping("/v1/client-files/{id}/share-links")
    @com.nexora.core.api.middleware.RequirePermission("share_link:create")
    fun list(@PathVariable id: UUID): ResponseEntity<List<ShareLinkResponse>> {
        return ResponseEntity.ok(service.list(id))
    }

    @DeleteMapping("/v1/client-files/{id}/share-links/{slId}")
    @com.nexora.core.api.middleware.RequirePermission("share_link:manage")
    fun revoke(@PathVariable id: UUID, @PathVariable slId: UUID): ResponseEntity<ShareLinkResponse> {
        return ResponseEntity.ok(service.revoke(slId))
    }

    @GetMapping("/v1/client-files/{id}/share-links/{slId}/access-logs")
    @com.nexora.core.api.middleware.RequirePermission("share_link:manage")
    fun accessLogs(@PathVariable id: UUID, @PathVariable slId: UUID): ResponseEntity<List<ShareLinkAccessLog>> {
        return ResponseEntity.ok(service.accessLogs(slId))
    }
}
