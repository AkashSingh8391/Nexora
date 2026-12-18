package com.haawks.core.controller

import com.haawks.core.api.middleware.RequirePermission
import com.haawks.core.service.FirmService
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/v1/firms")
class FirmController(private val firmService: FirmService) {

    @PostMapping
    @RequirePermission("firm:write")
    fun create(@Valid @RequestBody req: CreateFirmRequest): ResponseEntity<FirmResponse> {
        return ResponseEntity.status(HttpStatus.CREATED).body(firmService.create(req))
    }

    @GetMapping("/{firmId}")
    @RequirePermission("firm:read")
    fun get(@PathVariable firmId: String): ResponseEntity<FirmResponse> {
        // Tenant-scoped in FirmService: a foreign-tenant firmId yields null,
        // never another firm's record (doc §7 object-level access, §18 cross-
        // tenant negative tests).
        val firm = firmService.get(firmId)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(firm)
    }

    @GetMapping
    @RequirePermission("firm:read")
    fun list(): ResponseEntity<List<FirmResponse>> {
        return ResponseEntity.ok(firmService.listAll())
    }

    // ── Drive v2 (V28): firm-level drive / sharing / retention settings ────

    /** The caller firm's drive + sharing settings (dashboard storage panel,
     *  Settings UI: recovery window, watermark, link-expiry ceiling, quota). */
    @GetMapping("/settings")
    @RequirePermission("firm:read")
    fun settings(): ResponseEntity<FirmService.FirmSettings> {
        return ResponseEntity.ok(firmService.getSettings())
    }

    /** Update the caller firm's drive + sharing settings. Each body field is
     *  optional — a missing field keeps its current value. */
    @PutMapping("/settings")
    @RequirePermission("firm:write")
    fun updateSettings(@Valid @RequestBody req: UpdateFirmSettingsRequest): ResponseEntity<FirmService.FirmSettings> {
        return ResponseEntity.ok(
            firmService.updateSettings(
                req.recycleBinRecoveryDays,
                req.shareWatermarkEnabled,
                req.shareLinkMaxExpiryDays,
                req.storageQuotaBytes
            )
        )
    }

    /** Firm-wide storage usage + quota (dashboard storage panel, §5). */
    @GetMapping("/storage-usage")
    @RequirePermission("firm:read")
    fun storageUsage(): ResponseEntity<FirmService.FirmStorageUsage> {
        return ResponseEntity.ok(firmService.storageUsage())
    }
}

/** Partial firm-settings update: every field optional (null = keep current). */
data class UpdateFirmSettingsRequest(
    val recycleBinRecoveryDays: Int? = null,
    val shareWatermarkEnabled: Boolean? = null,
    val shareLinkMaxExpiryDays: Int? = null,
    val storageQuotaBytes: Long? = null
)

data class CreateFirmRequest(
    @field:NotBlank(message = "Name is required")
    val name: String,

    val companyNumber: String? = null,
    val city: String? = null,
    val postcode: String? = null,
    val country: String? = "GB",
    val email: String? = null
)

data class FirmResponse(
    val id: String,
    val name: String,
    val companyNumber: String?,
    val city: String?,
    val postcode: String?,
    val country: String?,
    val email: String?,
    val createdAt: String,
    /** §12 Q16-Q21 onboarding profile (whitelisted fields), when stored. */
    val onboardingProfile: Map<String, String>? = null
)
