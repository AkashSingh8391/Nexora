package com.nexora.core.controller

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.service.PlatformService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Platform-operations surface for the SYSTEM_ADMIN console: cross-tenant,
 * METADATA ONLY. Gated on `platform:read` (held by the seeded SYSTEM_ADMIN
 * role, plus the `*` wildcard), so firm-level staff can never call it —
 * the RBAC interceptor rejects them before a query runs. Cross-tenant
 * visibility comes from the V12 `platform_ops_*` SECURITY DEFINER views,
 * the only sanctioned path; no firm file/email/chat content is exposed
 * (PRD privacy boundary).
 */
@RestController
@RequestMapping("/api/v1/platform")
class PlatformController(private val platform: PlatformService) {

    /** Overview dashboard: firm/member/pending counts, active holds, latest event. */
    @GetMapping("/overview")
    @RequirePermission("platform:read")
    fun overview(): ResponseEntity<Map<String, Any?>> = ResponseEntity.ok(platform.overview())

    /** Verification queue: unverified (PENDING) members across all firms. */
    @GetMapping("/queue")
    @RequirePermission("platform:read")
    fun queue(): ResponseEntity<List<Map<String, Any?>>> = ResponseEntity.ok(platform.queue())

    /** Firm directory: firm + usage metadata across all firms. */
    @GetMapping("/firms")
    @RequirePermission("platform:read")
    fun firms(@RequestParam(defaultValue = "200") limit: Int): ResponseEntity<List<Map<String, Any?>>> {
        val clamped = limit.coerceIn(1, 500)
        return ResponseEntity.ok(platform.firms(clamped))
    }

    /** Cross-tenant governance history (audit action/resource, no payloads). */
    @GetMapping("/audit")
    @RequirePermission("platform:read")
    fun audit(@RequestParam(defaultValue = "50") limit: Int): ResponseEntity<List<Map<String, Any?>>> {
        val clamped = limit.coerceIn(1, 500)
        return ResponseEntity.ok(platform.audit(clamped))
    }

    /**
     * "Approve" action: activate a firm's PENDING members (PENDING → ACTIVE),
     * which flips that firm's dashboard from Pending to Active. A WRITE, so
     * it is gated on `platform:manage` (not the read permission) — the seeded
     * SYSTEM_ADMIN role holds both. Cross-tenant via the V14 SECURITY
     * DEFINER function; the decision is sealed into the audit chain.
     */
    @PostMapping("/firms/{firmId}/approve")
    @RequirePermission("platform:manage")
    fun approve(@PathVariable firmId: String): ResponseEntity<Map<String, Any?>> {
        val affected = platform.approveFirm(firmId)
        return ResponseEntity.ok(mapOf("firmId" to firmId, "approved" to affected))
    }
}
