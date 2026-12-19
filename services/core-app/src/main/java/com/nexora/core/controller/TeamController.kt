package com.nexora.core.controller

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.dto.AddMemberRequest
import com.nexora.core.dto.CreateRoleRequest
import com.nexora.core.dto.DeactivateMemberRequest
import com.nexora.core.dto.MemberResponse
import com.nexora.core.dto.ReassignRoleRequest
import com.nexora.core.dto.RejectMemberRequest
import com.nexora.core.dto.RoleResponse
import com.nexora.core.dto.SetMemberPasswordRequest
import com.nexora.core.service.TeamService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

/**
 * Team / role-identification for a firm. All routes are scoped to the
 * requesting tenant+firm (via JWT context / TenantContext) and gated by
 * `user:manage` — i.e. firm admins and system admins only.
 */
@RestController
@RequestMapping("/api/v1/team")
class TeamController(private val teamService: TeamService) {

    @GetMapping("/members")
    @RequirePermission("user:manage")
    fun members(): ResponseEntity<List<MemberResponse>> {
        return ResponseEntity.ok(teamService.members())
    }

    @PostMapping("/members")
    @RequirePermission("user:manage")
    fun addMember(@Valid @RequestBody req: AddMemberRequest): ResponseEntity<MemberResponse> {
        return ResponseEntity.status(HttpStatus.CREATED).body(teamService.addMember(req))
    }

    /**
     * Firm-admin approval of a PENDING_APPROVAL member. Flips the member to
     * PENDING (activation-ready) and re-sends the invitation email so the
     * member can complete their own sign-in. Gated on `user:manage`,
     * same-tenant — the Firm Admin approves members of THEIR OWN firm only.
     */
    @PostMapping("/members/{userId}/approve")
    @RequirePermission("user:manage")
    fun approveMember(@PathVariable userId: String): ResponseEntity<MemberResponse> {
        return ResponseEntity.ok(teamService.approveMember(userId))
    }

    /**
     * Firm-admin rejection of a PENDING_APPROVAL member: revokes the
     * invitation (logical delete) and seals the reason into the audit chain.
     */
    @PostMapping("/members/{userId}/reject")
    @RequirePermission("user:manage")
    fun rejectMember(@PathVariable userId: String,
                     @Valid @RequestBody req: RejectMemberRequest): ResponseEntity<Void> {
        teamService.rejectMember(userId, req.reason)
        return ResponseEntity.noContent().build()
    }

    /** The "role identification" action — assign a role to a member. */
    @PutMapping("/members/{userId}/role")
    @RequirePermission("user:manage")
    fun assignRole(@PathVariable userId: String, @Valid @RequestBody req: ReassignRoleRequest): ResponseEntity<MemberResponse> {
        return ResponseEntity.ok(teamService.assignRole(userId, req))
    }

    /**
     * Deactivate (suspend) a member — leaver workflow (§7 "leaver
     * deactivation"). Sets status=SUSPENDED, which the access layer checks
     * on every file/grant decision, so the member's file and grant access
     * stops immediately (grants stay in the DB for history — a reinstated
     * member regains access automatically). Sealed into the audit chain.
     */
    @PostMapping("/members/{userId}/deactivate")
    @RequirePermission("user:manage")
    fun deactivateMember(@PathVariable userId: String,
                         @Valid @RequestBody req: DeactivateMemberRequest): ResponseEntity<Void> {
        teamService.deactivateMember(userId, req.reason)
        return ResponseEntity.noContent().build()
    }

    /** Reinstated a previously-deactivated member to ACTIVE. */
    @PostMapping("/members/{userId}/reinstate")
    @RequirePermission("user:manage")
    fun reinstateMember(@PathVariable userId: String): ResponseEntity<Void> {
        teamService.reinstateMember(userId)
        return ResponseEntity.noContent().build()
    }

    /** Invited-member hand-off: give a member (hasPassword=false) their first credentials. */
    @PostMapping("/members/{userId}/password")
    @RequirePermission("user:manage")
    fun setMemberPassword(@PathVariable userId: String, @Valid @RequestBody req: SetMemberPasswordRequest): ResponseEntity<Void> {
        teamService.setMemberPassword(userId, req.password)
        return ResponseEntity.noContent().build()
    }

    @GetMapping("/roles")
    @RequirePermission("user:manage")
    fun roles(): ResponseEntity<List<RoleResponse>> {
        return ResponseEntity.ok(teamService.roles())
    }

    @PostMapping("/roles")
    @RequirePermission("user:manage")
    fun createRole(@Valid @RequestBody req: CreateRoleRequest): ResponseEntity<RoleResponse> {
        return ResponseEntity.status(HttpStatus.CREATED).body(teamService.createRole(req))
    }
}
