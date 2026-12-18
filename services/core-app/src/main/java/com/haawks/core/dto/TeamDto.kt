package com.haawks.core.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty

// ── Members ────────────────────────────────────────────────────────────────
data class MemberResponse(
    val id: String,
    val email: String,
    val firstName: String?,
    val lastName: String?,
    val status: String,
    val roleId: String?,
    val roleName: String?,
    val lastLoginAt: String?,
    /** True when the member has credentials to sign in; false = still needs a password hand-off. */
    val hasPassword: Boolean = false
)

data class AddMemberRequest(
    @field:NotBlank @field:Email
    val email: String,
    @field:NotBlank val roleId: String,
    val firstName: String? = null,
    val lastName: String? = null,
    /** Client business type (LLC, LLP, sole trader…) — stored in the
     *  invitation outbox event so the welcome email reflects it. */
    val businessType: String? = null
)

data class ReassignRoleRequest(
    @field:NotBlank val roleId: String
)

data class SetMemberPasswordRequest(
    @field:NotBlank
    @field:jakarta.validation.constraints.Size(min = 10, max = 128, message = "Password must be 10-128 characters")
    val password: String
)

data class DeactivateMemberRequest(
    /** Free-text leaver reason, sealed into the audit event details. */
    val reason: String? = null
)

data class RejectMemberRequest(
    /** Free-text rejection reason, sealed into the audit event details. */
    val reason: String? = null
)

// ── Roles ────────────────────────────────────────────────────────────────────
data class RoleResponse(
    val id: String,
    val name: String,
    val description: String?,
    val permissions: List<String>,
    // Jackson's Bean-naming rule drops the `is` prefix on boolean getters, so
    // without this the field serialized as `"system": true` — the web client
    // (which reads `isSystem`) then found no system STAFF role and the
    // invite UI dead-ended with "Select a configured role in Manage roles".
    @get:com.fasterxml.jackson.annotation.JsonProperty("isSystem")
    val isSystem: Boolean
)

data class CreateRoleRequest(
    @field:NotBlank val name: String,
    val description: String? = null,
    /** List, not String — `@NotBlank` has no validator for List<E> and
     *  throws HV000030 (500) on any role creation; @NotEmpty is the right one. */
    @field:NotEmpty val permissions: List<String>
)
