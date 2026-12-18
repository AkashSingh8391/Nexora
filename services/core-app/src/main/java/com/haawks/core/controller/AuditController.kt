package com.haawks.core.controller

import com.haawks.core.api.middleware.RequirePermission
import com.haawks.core.service.AuditRecorder
// verifyChain() returns Map<String, Any?> (brokenAtSeq is nullable)
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * Admin audit surface — the live view of the firm's tamper-evident log.
 * Reads the SAME chain identity-service and core-app both write into, and
 * exposes the chain-verification result so an admin can see at a glance
 * whether the log is intact. Gated by `user:manage` (firm admins only).
 */
@RestController
@RequestMapping("/api/v1/audit")
class AuditController(private val audit: AuditRecorder) {

    /** Most recent chained audit events for this firm (newest first). */
    @GetMapping("/events")
    @RequirePermission("user:manage")
    fun events(@RequestParam(defaultValue = "100") limit: Int,
               @RequestParam(required = false) action: String?): ResponseEntity<List<Map<String, Any?>>> {
        val clamped = limit.coerceIn(1, 500)
        return ResponseEntity.ok(audit.events(clamped, action))
    }

    /** Recompute the hash chain; `ok=false` + `brokenAtSeq` = tampering detected. */
    @GetMapping("/verify")
    @RequirePermission("user:manage")
    fun verify(): ResponseEntity<Map<String, Any?>> {
        return ResponseEntity.ok(audit.verifyChain())
    }
}
