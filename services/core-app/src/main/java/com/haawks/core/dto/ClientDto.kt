package com.haawks.core.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

// ── Request ────────────────────────────────────────────────────────────────
data class CreateClientRequest(
    @field:NotBlank(message = "Client name is required")
    @field:Size(min = 1, max = 255, message = "Client name must be 1-255 characters")
    val name: String,

    @field:NotBlank(message = "Client type is required")
    @field:Pattern(
        regexp = "^(LIMITED_COMPANY|SOLE_TRADER|PARTNERSHIP)$",
        message = "Client type must be one of: LIMITED_COMPANY, SOLE_TRADER, PARTNERSHIP"
    )
    val clientType: String,

    @field:NotEmpty(message = "At least one email address is required")
    @field:Size(min = 1, max = 10, message = "Maximum 10 email addresses allowed")
    val emails: List<@NotBlank(message = "Email cannot be blank") @Email(message = "Invalid email format") String>,

    @field:Size(max = 30, message = "Phone number must be under 30 characters")
    val phone: String? = null,

    @field:Size(max = 255, message = "Address line 1 must be under 255 characters")
    val addressLine1: String? = null,

    @field:Size(max = 100, message = "City must be under 100 characters")
    val city: String? = null,

    @field:Pattern(regexp = "^[A-Z0-9 ]{1,20}$", message = "Invalid postcode format")
    val postcode: String? = null,

    @field:Pattern(regexp = "^[A-Z]{2}$", message = "Country must be a 2-letter ISO code (e.g. GB)")
    val country: String? = "GB",

    @field:Size(max = 255, message = "Notes must be under 255 characters")
    val notes: String? = null
)

// ── Update ────────────────────────────────────────────────────────────────
data class UpdateClientRequest(
    @field:Size(min = 1, max = 255, message = "Client name must be 1-255 characters")
    val name: String? = null,

    @field:Size(max = 255, message = "Notes must be under 255 characters")
    val notes: String? = null,

    @field:Pattern(
        regexp = "^(LIMITED_COMPANY|SOLE_TRADER|PARTNERSHIP)$",
        message = "Client type must be one of: LIMITED_COMPANY, SOLE_TRADER, PARTNERSHIP"
    )
    val clientType: String? = null,

    @field:Size(min = 1, max = 10, message = "Maximum 10 email addresses allowed")
    val emails: List<@NotBlank(message = "Email cannot be blank") @Email(message = "Invalid email format") String>? = null,

    @field:Size(max = 30, message = "Phone number must be under 30 characters")
    val phone: String? = null,

    @field:Size(max = 255, message = "Address line 1 must be under 255 characters")
    val addressLine1: String? = null,

    @field:Size(max = 100, message = "City must be under 100 characters")
    val city: String? = null,

    @field:Pattern(regexp = "^[A-Z0-9 ]{1,20}$", message = "Invalid postcode format")
    val postcode: String? = null,

    @field:Pattern(regexp = "^[A-Z]{2}$", message = "Country must be a 2-letter ISO code (e.g. GB)")
    val country: String? = null
) {
    init {
        require(name != null || clientType != null || emails != null || phone != null ||
                addressLine1 != null || city != null || postcode != null || country != null ||
                notes != null) {
            "At least one field must be provided for update"
        }
    }
}

// ── Phase 7: client activity & audit history ───────────────────────────────
// A read-only projection over the tamper-evident audit chain (no separate
// logging system). Each item keeps chainSeq + eventHash so consumers can
// verify integrity against the firm's full chain.

/**
 * Security-audit ISSUE 4: `var` (not `val`) so Spring's property binding can
 * actually set the query params. With immutable `val`s the binder silently
 * left the defaults in place and `order=DIAGONAL` / `size=200` / `page=-1`
 * were *ignored* — no 400, no error, just wrong pagination. The init block
 * still guards constructor use; ClientActivityService re-validates the bound
 * object (bound values beat constructor values, so only the service check
 * can 400).
 */
data class ClientActivitiesRequest(
    var page: Int = 0,
    var size: Int = 20,
    var order: String = "DESC",
    var action: String? = null
) {
    init {
        require(page >= 0) { "Page must be >= 0" }
        require(size in 1..100) { "Size must be between 1 and 100" }
        require(order.equals("ASC", true) || order.equals("DESC", true)) {
            "order must be ASC or DESC"
        }
        require(
            action == null ||
                action in setOf(
                    "CLIENT_CREATED", "CLIENT_UPDATED", "CLIENT_STATUS_CHANGED",
                    "CLIENT_ARCHIVED", "CLIENT_RESTORED", "STAFF_ASSIGNED", "STAFF_REMOVED"
                )
        ) { "action must be one of the tracked client-lifecycle actions" }
    }
}

data class ClientActivityItem(
    val id: String,
    /** Raw audit action, e.g. `client.created`. */
    val action: String,
    /** Spec display name, e.g. `CLIENT_CREATED`. */
    val actionName: String,
    val actorUserId: String?,
    val actorName: String?,
    val occurredAt: String,
    val chainSeq: Long?,
    val eventHash: String?,
    val details: Map<String, Any?>
)

data class ClientActivitiesResponse(
    val clientId: String,
    val activities: List<ClientActivityItem>,
    val pagination: PaginationMeta
)

// ── Phase 6: staff / partner assignment on clients ─────────────────────────
// An assignment is a write grant on the client's DEDICATED client file
// (the existing object-level access model) — no separate assignment table.

data class AssignClientRequest(
    @field:NotBlank(message = "userId is required")
    val userId: String
)

data class ClientAssignmentResponse(
    val id: String,
    val clientId: String,
    val userId: String,
    val userName: String,
    val role: String,
    val clientFileId: String,
    val permission: String,
    val assignedAt: java.time.Instant
)

data class AssignedClientResponse(
    val clientId: String,
    val name: String,
    val status: String,
    /** How the caller reaches this client: "direct" (Phase 6 assignment
     *  grant on the dedicated file) or "work_group" (existing §406
     *  membership grant). */
    val permission: String
)

// ── Status / archive lifecycle ─────────────────────────────────────────────
data class ChangeClientStatusRequest(
    @field:NotBlank(message = "Status is required")
    @field:Pattern(
        regexp = "^(ACTIVE|INACTIVE)$",
        message = "Status must be one of: ACTIVE, INACTIVE (use /archive and /restore for ARCHIVED)"
    )
    val status: String
)

data class ClientLifecycleResponse(
    val id: String,
    val name: String,
    val status: String,
    val archived: Boolean,
    val updatedAt: String
)

// ── List / Search ───────────────────────────────────────────────────────────
data class ClientListRequest(
    val search: String? = null,
    val status: String? = null,
    val type: String? = null,
    // Normal listings exclude archived clients; pass true to list them.
    val archived: Boolean = false,
    val page: Int = 0,
    val size: Int = 20,
    val sortBy: String = "createdAt",
    val sortDirection: String = "DESC"
) {
    init {
        require(page >= 0) { "Page must be >= 0" }
        require(size in 1..100) { "Size must be between 1 and 100" }
        require(
            sortBy.equals("name", true) ||
            sortBy.equals("createdAt", true) ||
            sortBy.equals("updatedAt", true) ||
            sortBy.equals("clientType", true)
        ) { "sortBy must be one of: name, createdAt, updatedAt, clientType" }
        require(
            sortDirection.equals("ASC", true) ||
            sortDirection.equals("DESC", true)
        ) { "sortDirection must be ASC or DESC" }
    }
}

data class ClientListResponse(
    val clients: List<ClientResponse>,
    val pagination: PaginationMeta
)

data class PaginationMeta(
    val page: Int,
    val size: Int,
    val totalElements: Long,
    val totalPages: Int,
    val hasNext: Boolean,
    val hasPrevious: Boolean
)

// ── Response ───────────────────────────────────────────────────────────────
data class ClientResponse(
    val id: String,
    val name: String,
    val clientType: String,
    val emails: List<String>,
    val phone: String?,
    val address: ClientAddressResponse?,
    val status: String,
    /** Firm-managed; editable in the profile. Null when unset. */
    val notes: String? = null,
    val clientFileId: String?,
    val createdAt: String,
    val updatedAt: String,
    /** System-generated: the acting user who created the record. */
    val createdBy: String? = null
)

data class ClientAddressResponse(
    val addressLine1: String?,
    val city: String?,
    val postcode: String?,
    val country: String?
)
