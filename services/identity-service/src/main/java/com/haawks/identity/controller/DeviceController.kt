package com.haawks.identity.controller

import com.haawks.identity.service.DeviceService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.util.*

/**
 * Device review / session control (§7: "review active devices, end sessions
 * and set an auto-lock timer"). All routes are BFF-pattern: the JWT filter
 * authenticates and publishes the trusted tenant/firm context; the user
 * only ever sees their own devices.
 */
@RestController
@RequestMapping("/api/v1/devices")
class DeviceController(private val deviceService: DeviceService) {

    /** List active (non-revoked) devices for the authenticated user. */
    @GetMapping
    fun list(@RequestAttribute("X-User-ID") userId: String,
             @RequestAttribute(value = "X-Tenant-ID", required = false) tenantId: String?,
             @RequestAttribute(value = "X-Firm-ID", required = false) firmId: String?): ResponseEntity<List<Map<String, Any?>>> {
        val devices = deviceService.listDevices(userId, tenantId, firmId)
        return ResponseEntity.ok(devices.map { d ->
            mapOf(
                "id" to d.id.toString(),
                "deviceName" to d.deviceName,
                "deviceType" to d.deviceType,
                "lastUsedAt" to d.lastUsedAt.toString(),
                "createdAt" to d.createdAt.toString()
            )
        })
    }

    /** Enroll a new device (self-enrollment during MFA setup). */
    @PostMapping
    fun enroll(@RequestAttribute("X-User-ID") userId: String,
               @RequestAttribute(value = "X-Tenant-ID", required = false) tenantId: String?,
               @RequestAttribute(value = "X-Firm-ID", required = false) firmId: String?,
               @Valid @RequestBody req: DeviceEnrollRequest): ResponseEntity<Map<String, Any?>> {
        val device = deviceService.enrollDevice(userId, req.deviceName, req.deviceType, tenantId, firmId)
        return ResponseEntity.ok(mapOf(
            "id" to device.id.toString(),
            "deviceName" to device.deviceName,
            "deviceType" to device.deviceType,
            "lastUsedAt" to device.lastUsedAt.toString()
        ))
    }

    /** Revoke a device (end session / remove trusted device). */
    @DeleteMapping("/{deviceId}")
    fun revoke(@RequestAttribute("X-User-ID") userId: String,
               @RequestAttribute(value = "X-Tenant-ID", required = false) tenantId: String?,
               @RequestAttribute(value = "X-Firm-ID", required = false) firmId: String?,
               @PathVariable deviceId: String): ResponseEntity<Void> {
        deviceService.revokeDevice(userId, deviceId, tenantId, firmId)
        return ResponseEntity.noContent().build()
    }

    // ── Auto-lock timer (§120: "set an auto-lock timer") ─────────────────────

    /** Get the caller's auto-lock timer (idle minutes, 0 = off). */
    @GetMapping("/auto-lock")
    fun getAutoLock(@RequestAttribute("X-User-ID") userId: String): ResponseEntity<Map<String, Any>> {
        return ResponseEntity.ok(mapOf("autoLockMinutes" to deviceService.getAutoLock(userId)))
    }

    /**
     * Set the caller's auto-lock timer. 0 disables; capped at 480 (8 h).
     *
     * The body is OPTIONAL: an absent/empty body resets the timer to off (0)
     * instead of erroring. A well-formed out-of-range value is clamped to the
     * documented [0,480] range; a non-numeric value is a 400 (malformed body),
     * never a 500.
     */
    @PostMapping("/auto-lock")
    fun setAutoLock(@RequestAttribute("X-User-ID") userId: String,
                    @RequestAttribute(value = "X-Tenant-ID", required = false) tenantId: String?,
                    @RequestAttribute(value = "X-Firm-ID", required = false) firmId: String?,
                    @RequestBody(required = false) req: AutoLockRequest?): ResponseEntity<Map<String, Any>> {
        // Absent body OR omitted field → 0 (timer off): the documented reset semantics.
        val minutes = deviceService.setAutoLock(userId, req?.autoLockMinutes ?: 0, tenantId, firmId)
        return ResponseEntity.ok(mapOf("autoLockMinutes" to minutes))
    }
}

data class AutoLockRequest(
    // Nullable: an omitted field must deserialize as null, not fail the whole
    // request with a 500 (strict Jackson cannot map a missing value into a
    // primitive int). The controller treats null as 0 (timer off).
    @field:org.jetbrains.annotations.Nullable val autoLockMinutes: Int? = null
)

data class DeviceEnrollRequest(
    @field:jakarta.validation.constraints.NotBlank(message = "Device name is required")
    @field:jakarta.validation.constraints.Size(min = 2, max = 255, message = "Device name must be 2-255 characters")
    val deviceName: String,
    val deviceType: String = "browser"
)
