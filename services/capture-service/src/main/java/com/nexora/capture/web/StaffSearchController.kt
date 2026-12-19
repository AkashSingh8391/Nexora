package com.nexora.capture.web

import com.nexora.capture.search.DocumentSearchService
import jakarta.servlet.http.HttpServletRequest
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * Sprint 6 (F3) — the staff document search + capture-log feed, the staff
 * facade's second endpoint family (the review/correction/filing ones live in
 * [ReviewStaffController]). Same security posture as the review facade: the
 * acting tenant / firm / user come ONLY from the verified JWT
 * ([JwtContextFilter]) — never from client headers — and the search runs the
 * SAME two-tier capability + grant gates the filing stage uses
 * ([DocumentSearchService]). No new authorisation surface.
 *
 * Endpoints (all require a valid Bearer token):
 *  GET /api/v1/staff/documents/search? q=&clientId=&type=&category=&
 *                                      source=&from=&to=&limit=
 *      The permission-filtered document search (F3.4 "full-text query with
 *      filters (client, type, category, date, source)").
 *  GET /api/v1/staff/documents/capture-log?limit=
 *      The F3.2 "capture log highlights" feed (recent captures + source).
 */
@RestController
@RequestMapping("/api/v1/staff/documents")
class StaffSearchController(
    private val search: DocumentSearchService,
) {
    private fun boundary(value: String?, end: Boolean = false): Instant? {
        if (value.isNullOrBlank()) return null
        return try {
            if (value.length != 10) Instant.parse(value) else {
                val start = LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC)
                if (end) start.plusDays(1).toInstant().minusMillis(1) else start.toInstant()
            }
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("Use an ISO date or timestamp")
        }
    }

    @GetMapping("/search")
    fun search(
        request: HttpServletRequest,
        @RequestParam("q", required = false) q: String?,
        @RequestParam("clientId", required = false) clientId: String?,
        @RequestParam("type", required = false) type: String?,
        @RequestParam("category", required = false) category: String?,
        @RequestParam("source", required = false) source: String?,
        @RequestParam("from", required = false)
        from: String?,
        @RequestParam("to", required = false)
        to: String?,
        @RequestParam("limit", required = false, defaultValue = "50") limit: Int,
    ): List<Map<String, Any?>> {
        val rows = search.search(
            actingTenant(request), actingFirm(request), actingUser(request),
            q = q, clientId = clientId, documentType = type, category = category,
            source = source, from = boundary(from), to = boundary(to, true), limit = limit,
        )
        return rows.map {
            mapOf(
                "documentId" to it.documentId,
                "clientFileId" to it.clientFileId,
                "clientId" to it.clientId,
                "clientName" to it.clientName,
                "originalName" to it.originalName,
                "documentType" to it.documentType,
                "category" to it.category,
                "source" to it.source,
                "uploadedAt" to it.uploadedAt?.toString(),
                "sizeBytes" to it.sizeBytes,
            )
        }
    }

    @GetMapping("/capture-log")
    fun captureLog(
        request: HttpServletRequest,
        @RequestParam("limit", required = false, defaultValue = "20") limit: Int,
    ): List<Map<String, Any?>> {
        val rows = search.captureLog(actingTenant(request), actingFirm(request), actingUser(request), limit)
        return rows.map {
            mapOf(
                "documentId" to it.documentId,
                "originalName" to it.originalName,
                "source" to it.source,
                "uploadedBy" to it.uploadedBy,
                "capturedAt" to it.capturedAt?.toString(),
                "status" to it.status,
            )
        }
    }

    // ── context: ONLY from the verified JWT attributes (never X-* headers) ─

    private fun actingTenant(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.tenant") as? String) {
            "Missing authenticated tenant context — a valid Bearer token is required"
        }

    private fun actingFirm(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.firm") as? String) {
            "Missing authenticated firm context — a valid Bearer token is required"
        }

    private fun actingUser(request: HttpServletRequest): String =
        requireNotNull(request.getAttribute("jwt.user") as? String) {
            "Missing authenticated user context — a valid Bearer token is required"
        }
}
