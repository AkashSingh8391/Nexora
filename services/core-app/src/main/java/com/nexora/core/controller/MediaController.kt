package com.nexora.core.controller

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.MediaDocument
import com.nexora.core.service.DocumentOpsService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Firm-wide media sections — the aggregate listing behind the Videos /
 * Photos &amp; Images / Audio workspace pages. Each page shows media across
 * the whole firm workspace (every client file the caller can read), filtered
 * to one MIME family, so uploads re-appear after a refresh from the
 * persisted `files` rows.
 *
 * Reads only: playback, download, preview, versioning and the recycle bin
 * stay on the per-document [com.nexora.core.controller.DocumentsController]
 * routes, keyed by the `documentId`/`clientFileId` this listing returns.
 *
 * Security: gated on `client_file:read` + the caller's object-level grants
 * (only readable client files are queried) + tenant scoping in the SQL —
 * no other firm's or tenant's media is ever returned.
 */
@RestController
@RequestMapping("/api/v1/media")
class MediaController(private val service: DocumentOpsService) {

    @GetMapping("/{type}")
    @RequirePermission("client_file:read")
    fun list(@PathVariable type: String): ResponseEntity<List<MediaDocument>> {
        return ResponseEntity.ok(service.firmMedia(type))
    }
}
