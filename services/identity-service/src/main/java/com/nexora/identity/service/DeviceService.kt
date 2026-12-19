package com.nexora.identity.service

import com.nexora.identity.domain.UserDevice
import com.nexora.identity.repository.UserDeviceRepository
import com.nexora.identity.repository.UserRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.*

/**
 * Device review / session control (§7: "review active devices, end sessions
 * and set an auto-lock timer").
 *
 * Tenant/firm scoping comes from the request attributes published by
 * JwtAuthFilter (X-Tenant-ID / X-Firm-ID), resolved from the verified JWT —
 * the identity service does not run TenantContext (that's core-app's
 * AuthInterceptor).
 */
@Service
class DeviceService(
    private val deviceRepo: UserDeviceRepository,
    private val auditService: AuditService,
    private val userRepository: UserRepository
) {

    @Transactional(readOnly = true)
    fun listDevices(userId: String, tenantId: String?, firmId: String?): List<UserDevice> {
        val tid = UUID.fromString(requireContext(tenantId, "tenant"))
        val fid = UUID.fromString(requireContext(firmId, "firm"))
        return deviceRepo.findByTenantIdAndFirmIdAndUserIdAndRevokedAtIsNull(
            tid, fid, UUID.fromString(userId)
        )
    }

    @Transactional
    fun enrollDevice(userId: String, deviceName: String, deviceType: String, tenantId: String?, firmId: String?): UserDevice {
        val tid = UUID.fromString(requireContext(tenantId, "tenant"))
        val fid = UUID.fromString(requireContext(firmId, "firm"))
        val uid = UUID.fromString(userId)

        val device = UserDevice(
            tenantId = tid,
            firmId = fid,
            userId = uid,
            deviceName = deviceName,
            deviceType = deviceType
        )
        val saved = deviceRepo.save(device)

        auditService.record(
            tenantId = tid,
            firmId = fid,
            action = AuditService.Actions.DEVICE_ENROLLED,
            resourceType = "device",
            actorUserId = uid,
            resourceId = saved.id,
            details = """{"device_name":"$deviceName","device_type":"$deviceType"}"""
        )
        return saved
    }

    @Transactional
    fun revokeDevice(userId: String, deviceId: String, tenantId: String?, firmId: String?): UserDevice {
        val tid = UUID.fromString(requireContext(tenantId, "tenant"))
        val fid = UUID.fromString(requireContext(firmId, "firm"))
        val uid = UUID.fromString(userId)
        val did = UUID.fromString(deviceId)

        val device = deviceRepo.findByIdAndTenantIdAndFirmIdAndUserId(did, tid, fid, uid)
            ?: throw NoSuchElementException("Device not found")

        device.revokedAt = Instant.now()
        val saved = deviceRepo.save(device)

        auditService.record(
            tenantId = tid,
            firmId = fid,
            action = AuditService.Actions.DEVICE_REVOKED,
            resourceType = "device",
            actorUserId = uid,
            resourceId = saved.id,
            details = """{"device_name":"${device.deviceName}"}"""
        )
        return saved
    }

    /**
     * §120 auto-lock timer: set the caller's idle timeout (minutes). The
     * value is persisted on the user row AND returned on every token pair
     * (`UserInfo.autoLockMinutes`), so the frontend can enforce the lock
     * locally. 0 disables the timer.
     */
    @Transactional
    fun setAutoLock(userId: String, minutes: Int, tenantId: String?, firmId: String?): Int {
        val uid = UUID.fromString(userId)
        val user = userRepository.findById(uid)
            .orElseThrow { NoSuchElementException("User not found") }

        val clamped = minutes.coerceIn(0, 480) // 0 = off, cap at 8 hours
        user.autoLockMinutes = clamped
        user.updatedAt = Instant.now()
        userRepository.save(user)

        auditService.record(
            tenantId = user.tenantId,
            firmId = user.firmId,
            action = AuditService.Actions.AUTO_LOCK_SET,
            resourceType = "user",
            actorUserId = uid,
            details = """{"auto_lock_minutes":$clamped}"""
        )
        return clamped
    }

    @Transactional(readOnly = true)
    fun getAutoLock(userId: String): Int {
        val user = userRepository.findById(UUID.fromString(userId))
            .orElseThrow { NoSuchElementException("User not found") }
        return user.autoLockMinutes
    }

    private fun requireContext(value: String?, label: String): String =
        value ?: throw IllegalStateException("Missing $label context in request")
}
