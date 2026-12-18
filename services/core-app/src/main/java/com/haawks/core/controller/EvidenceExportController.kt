package com.haawks.core.controller

import com.haawks.core.api.middleware.RequirePermission
import com.haawks.core.dto.EvidenceExportRequest
import com.haawks.core.service.EvidenceExportService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.*

@RestController
@RequestMapping("/api/v1/evidence")
class EvidenceExportController(private val evidenceService: EvidenceExportService) {

    /**
     * Generate an evidence pack for this firm (§189: "Firm Admin self-service
     * export by client, period and category").
     * Gated by evidence:export — FIRM_ADMIN and AUDITOR roles carry it.
     */
    @PostMapping("/export")
    @RequirePermission("evidence:export")
    fun export(@Valid @RequestBody req: EvidenceExportRequest): ResponseEntity<Map<String, Any?>> {
        val pack = evidenceService.generateEvidencePack(req.clientId, req.periodStart, req.periodEnd, req.category)
        return ResponseEntity.ok(mapOf(
            "exportId" to pack.exportId,
            "generatedAt" to pack.generatedAt,
            "period" to pack.period,
            "auditChain" to mapOf(
                "totalEvents" to pack.auditChain.totalEvents,
                "chainOk" to pack.auditChain.chainOk,
                "brokenAtSeq" to pack.auditChain.brokenAtSeq
            ),
            "fileCount" to pack.files.size,
            "integrity" to pack.integrity
        ))
    }

    /** Quick integrity check without generating a full pack. */
    @GetMapping("/integrity")
    @RequirePermission("audit:read")
    fun integrity(): ResponseEntity<Map<String, Any?>> {
        val pack = evidenceService.generateEvidencePack(null, null, null, null)
        return ResponseEntity.ok(mapOf(
            "chainOk" to pack.auditChain.chainOk,
            "brokenAtSeq" to pack.auditChain.brokenAtSeq,
            "totalEvents" to pack.auditChain.totalEvents,
            "fileCount" to pack.files.size
        ))
    }
}
