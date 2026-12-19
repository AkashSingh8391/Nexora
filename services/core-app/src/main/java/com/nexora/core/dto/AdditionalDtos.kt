package com.nexora.core.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.util.*

// ── MFA / Devices (Gap 2) ────────────────────────────────────────────────────

data class DeviceResponse(
    val id: String,
    val deviceName: String,
    val deviceType: String,
    val lastUsedAt: String?,
    val createdAt: String
)

data class DeviceEnrollRequest(
    @field:NotBlank(message = "Device name is required")
    @field:Size(min = 2, max = 255, message = "Device name must be 2-255 characters")
    val deviceName: String,
    val deviceType: String = "browser"
)

data class AutoLockRequest(
    val autoLockMinutes: Int? = null
)

// ── Client-file grants (Gap 4) ───────────────────────────────────────────────

data class GrantRequest(
    @field:NotBlank(message = "user_id is required") val userId: String,
    @field:NotBlank(message = "client_file_id is required") val clientFileId: String,
    val permission: String = "read",
    val expiresAt: String? = null
)

/**
 * Body for the idempotent permission setter (`PUT /grants/user/{userId}/client-file/{clientFileId}/permission`).
 * `permission` is the user's DIRECT level for that client file: `read`, `write`
 * or `none` (revoke). The UI's independent Read / Write toggles map onto it —
 * write-on ⇒ `write`, else read-on ⇒ `read`, else `none`. No expiry concept:
 * the toggles manage the level, and an existing grant's expiry is preserved
 * across in-place level changes (the legacy POST endpoint keeps
 * [GrantRequest]'s optional `expiresAt`).
 */
data class GrantPermissionRequest(
    @field:NotBlank(message = "permission is required") val permission: String
)

data class GrantResponse(
    val id: String,
    val userId: String,
    val clientFileId: String,
    val permission: String,
    val grantedAt: String,
    val expiresAt: String?
)

// ── Work Groups (Gap 5) ──────────────────────────────────────────────────────

data class WorkGroupRequest(
    @field:NotBlank(message = "Name is required")
    @field:Size(min = 2, max = 255, message = "Name must be 2-255 characters")
    val name: String,
    val description: String? = null,
    val clientId: String? = null
)

data class WorkGroupResponse(
    val id: String,
    val name: String,
    val description: String?,
    val clientId: String?,
    val status: String,
    val memberCount: Int,
    val createdAt: String
)

data class WorkGroupMemberRequest(
    @field:NotBlank(message = "user_id is required") val userId: String,
    val clientFileId: String? = null,
    val permission: String = "read"
)

// ── Tasks (Gap 5) ───────────────────────────────────────────────────────────

data class TaskRequest(
    @field:NotBlank(message = "Title is required")
    @field:Size(min = 2, max = 255, message = "Title must be 2-255 characters")
    val title: String,
    val description: String? = null,
    val workGroupId: String? = null,
    val assigneeId: String? = null,
    val dueDate: String? = null,
    val priority: String = "MEDIUM",
    // §407: "links to documents, email or checklist items"
    val documentId: String? = null,
    val emailId: String? = null,
    val checklistItemId: String? = null
)

data class TaskResponse(
    val id: String,
    val workGroupId: String?,
    val title: String,
    val description: String?,
    val assigneeId: String?,
    val dueDate: String?,
    val priority: String,
    val status: String,
    val createdAt: String
)

// ── Evidence export (Gap 3) ──────────────────────────────────────────────────

data class EvidenceExportRequest(
    val clientId: String? = null,
    val periodStart: String? = null,
    val periodEnd: String? = null,
    val category: String? = null,
    /** Optional — a missing key deserialises to null (Jackson does not apply
     *  Kotlin constructor defaults), so the body may be `{}`. */
    val format: String? = null
)

data class EvidenceExportResponse(
    val exportId: String,
    val status: String,
    val format: String,
    val createdAt: String
)
