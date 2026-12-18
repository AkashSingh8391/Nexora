package com.haawks.identity.service

import com.haawks.identity.config.IdentityProperties
import com.haawks.identity.domain.Firm
import com.haawks.identity.email.DeliveryResult
import com.haawks.identity.email.OtpEmailSender
import com.haawks.identity.domain.Role
import com.haawks.identity.domain.Session
import com.haawks.identity.domain.Tenant
import com.haawks.identity.domain.User
import com.haawks.identity.repository.FirmRepository
import com.haawks.identity.repository.RoleRepository
import com.haawks.identity.repository.SessionRepository
import com.haawks.identity.repository.TenantRepository
import com.haawks.identity.repository.UserRepository
import com.haawks.shared.tenant.TenantGucState
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * Tenant context bindings (RLS):
 *
 * identity-service is where tenants and their users come INTO the system, so
 * several flows are inherently PRE-TENANT — the acting tenant is only known
 * after a repository lookup, and onboarding provisions the tenant itself.
 * The session GUCs therefore follow a two-phase protocol per flow:
 *
 *   phase 1 (pre-tenant): bind ONE narrow, exact-key hint
 *     [TenantGucState.bindAuthEmail] / bindAuthUserId / bindAuthSessionHash
 *     — honoured by the V9 policy exceptions ONLY while app.current_tenant
 *     is empty; the lookup can never see or write across tenants.
 *   phase 2 (tenant known): [TenantGucState.bindTenant] — strict tenant
 *     policies take over and all hints are cleared.
 *
 * [TenantContextBinder] performs these on the shared thread-local; the
 * [com.haawks.shared.tenant.TenantAwareDataSource] pushes the current state
 * onto every new physical connection, so the very next repository call in
 * the same request already runs with the correct GUCs. Every request
 * ends with [TenantContextBinder.clear] so no hint leaks to the next.
 */
@Service
class AuthService(
    private val userRepository: UserRepository,
    private val firmRepository: FirmRepository,
    private val roleRepository: RoleRepository,
    private val jwtService: JwtService,
    private val tokenService: TokenService,
    private val otpService: OtpService,
    private val redis: StringRedisTemplate,
    private val props: IdentityProperties,
    private val sessionRepository: SessionRepository,
    private val auditService: AuditService,
    private val tenantRepository: TenantRepository,
    private val binder: TenantContextBinder,
    private val otpEmailSender: OtpEmailSender
) {
    private val passwordEncoder = BCryptPasswordEncoder()
    private val log = org.slf4j.LoggerFactory.getLogger(AuthService::class.java)

    /**
     * Deliver an OTP email through the pluggable [OtpEmailSender] (SMTP by
     * default). Transient/permanent delivery failures are logged, never
     * thrown — the code is already stored in Redis, so a failed mail send
     * must not break the request; the user can resend. A disabled sender
     * (no SMTP configured, e.g. local dev) is a no-op, leaving the
     * on-screen `debugCode` fallback as the dev-only path.
     */
    private fun deliverOtpEmail(to: String, subject: String, body: String) {
        val result = otpEmailSender.send(to, subject, body)
        when (result) {
            is DeliveryResult.Sent -> Unit
            is DeliveryResult.Failed ->
                log.warn("OTP mail to {} failed (permanent={}): {}", to, result.permanent, result.message)
        }
    }

    @org.springframework.transaction.annotation.Transactional
    fun register(request: RegisterRequest): AuthResponse {
        // Onboarding provisions the tenant being created (request body),
        // so the tenant GUC is bound up front; all INSERTs in this
        // transaction (registry row, firm, role, user, audit) resolve
        // against the strict tenant policies.
        binder.bindTenant(request.tenantId.toString())
        try {
            if (firmRepository.findByTenantIdAndNameAndDeletedAtIsNull(request.tenantId, request.firmName) != null) {
                throw IllegalArgumentException("Firm already exists for this tenant")
            }

            // The tenants registry has no other provisioning path in the MVP:
            // create it on first firm registration so the firm/audit FKs resolve.
            ensureTenant(request.tenantId, request.firmName)

            val firm = firmRepository.save(
                Firm(
                    tenantId = request.tenantId,
                    name = request.firmName,
                    companyNumber = request.companyNumber,
                    onboardingProfile = request.onboardingProfile?.filterKeys { it in onboardingFields },
                    email = request.adminEmail,
                    city = request.city,
                    postcode = request.postcode,
                    country = getCountryCode(request.country)
                )
            )

            val adminRole = roleRepository.save(
                Role(
                    firmId = firm.id,
                    name = "FIRM_ADMIN",
                    description = "Full firm administrative access",
                    permissions = "[\"*\"]",
                    isSystem = true
                )
            )

            val admin = userRepository.save(
                User(
                    tenantId = request.tenantId,
                    firmId = firm.id,
                    email = request.adminEmail,
                    emailVerified = false,
                    firstName = request.onboardingProfile?.get("Full name")?.trim()?.substringBefore(' '),
                    lastName = request.onboardingProfile?.get("Full name")?.trim()?.substringAfter(' ', "")?.ifBlank { null },
                    passwordHash = passwordEncoder.encode(request.adminPassword),
                    roleId = adminRole.id,
                    status = "PENDING"
                )
            )

            auditService.record(
                tenantId = request.tenantId,
                firmId = firm.id,
                action = AuditService.Actions.ACCOUNT_CREATED,
                resourceType = AuditService.Resources.FIRM,
                actorUserId = admin.id,
                actorType = AuditService.Actors.SYSTEM,
                resourceId = firm.id
            )

            return AuthResponse(
                firmId = firm.id,
                userId = admin.id,
                roleId = adminRole.id,
                message = "Firm and admin user created. Verify your email to activate."
            )
        } finally {
            binder.clear()
        }
    }

    /**
     * Normalise the register payload's country into the 2-char code the
     * `firms.country VARCHAR(2)` column stores ("GB", "IN", ...). Accepts BOTH
     * forms clients send: a 2-letter ISO code (already-normalised input, e.g.
     * what core-app's FirmService defaults to) or a full English country name
     * ("United Kingdom" -> "GB"). Blank falls back to "GB". Anything else is
     * rejected with a clear 400 instead of a 500.
     */
    private fun getCountryCode(countryName: String?): String {
        if (countryName.isNullOrBlank()) return "GB"
        val input = countryName.trim().uppercase()
        if (input.length == 2) {
            return Locale.getISOCountries().firstOrNull { it == input }
                ?: throw IllegalArgumentException("Invalid country code: $countryName")
        }
        return Locale.getISOCountries().firstOrNull { code ->
            Locale("", code).getDisplayCountry(Locale.ENGLISH).equals(input, ignoreCase = true)
        } ?: throw IllegalArgumentException(
            "Invalid country name: $countryName (send an ISO code like \"GB\" or a full English country name)"
        )
    }

    fun login(request: LoginRequest): TokenPair {
        // A10 sign-in lockout: a user that exhausted their failed-password
        // budget is refused BEFORE any credential check — clean 429, and the
        // refusal does NOT extend the lock (the counter keeps its TTL).
        // Redis-backed so every replica enforces the same budget.
        val lockKey = "identity:lockout:login:${digest(request.email.lowercase())}"
        val failures = redis.opsForValue().get(lockKey)
        if (failures != null && failures.toLong() >= props.loginLockoutMaxAttempts) {
            log.warn("login refused: sign-in locked ({} failures) for {}", failures, lockKey)
            throw RateLimitedException(
                "Too many sign-in attempts. Try again in a few minutes."
            )
        }
        binder.bindAuthEmail(request.email)
        try {
            val user = userRepository.findByEmailAndDeletedAtIsNull(request.email)
                ?: throw IllegalArgumentException("Invalid credentials")
            // Tenant is now known — promote to the strict tenant context.
            binder.bindTenant(user.tenantId.toString())

            if (user.status == "SUSPENDED") {
                auditService.record(
                    tenantId = user.tenantId,
                    firmId = user.firmId,
                    action = AuditService.Actions.LOGIN_FAILED,
                    resourceType = AuditService.Resources.USER,
                    actorUserId = user.id,
                    details = """{"reason":"suspended"}"""
                )
                throw IllegalStateException("Account suspended")
            }
            when (user.status) {
                "PENDING_APPROVAL" ->
                    throw IllegalStateException("Your account is awaiting approval by your Firm Admin")
                "REJECTED" ->
                    throw IllegalStateException("Your invitation was rejected by your Firm Admin")
                "ACCEPTED" ->
                    throw IllegalStateException("Please verify your email to activate your account")
            }

            if (user.passwordHash == null || !passwordEncoder.matches(request.password, user.passwordHash)) {
                // Dev-only: when mustChangePassword is set, also try the
                // temporary password from Redis (or PostgreSQL fallback).
                if (user.mustChangePassword && validateTempPassword(request.password, user)) {
                    // Temp password matched — fall through to role lookup +
                    // issueTempPasswordChallenge below.
                } else {
                    auditService.record(
                        tenantId = user.tenantId,
                        firmId = user.firmId,
                        action = AuditService.Actions.LOGIN_FAILED,
                        resourceType = AuditService.Resources.USER,
                        actorUserId = user.id,
                        details = """{"reason":"bad_password"}"""
                    )
                    // A10: count the failed attempt toward the user's budget.
                    recordLoginFailure(lockKey)
                    throw IllegalArgumentException("Invalid credentials")
                }
            }

            // A10: the password (or the temp onboarding password) matched —
            // reset the failed-attempt budget for this user.
            redis.delete(lockKey)

            // Look up role early (used by mustChangePassword check below).
            val role = user.roleId?.let { roleRepository.findByIdAndFirmId(it, user.firmId) }
                ?: roleRepository.findByFirmIdAndNameAndIsSystemTrue(user.firmId, "FIRM_ADMIN")
                ?: throw IllegalStateException("No role assigned")

            // Dev-only: temp-password onboarding requires a forced password change.
            if (user.mustChangePassword) {
                return tokenService.issueTempPasswordChallenge(user, user.firmId, role)
            }

            // MFA gate: if the user has MFA enabled, return a temporary token pair
            // and require TOTP verification before issuing the real credentials.
            if (user.mfaEnabled && role.name == "FIRM_ADMIN") {
                auditService.record(
                    tenantId = user.tenantId,
                    firmId = user.firmId,
                    action = AuditService.Actions.MFA_ENFORCED,
                    resourceType = AuditService.Resources.USER,
                    actorUserId = user.id,
                    resourceId = user.id,
                    details = """{"reason":"mfa_required"}"""
                )
                return tokenService.issueMfaChallenge(user, user.firmId, role)
            }

            user.lastLoginAt = Instant.now()
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.LOGIN_SUCCESS,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"role":"${role.name}"}"""
            )

            return tokenService.issue(user, user.firmId, role)
        } finally {
            binder.clear()
        }
    }

    /**
     * A10 sign-in lockout bookkeeping. [recordLoginFailure] bumps the
     * per-user failed-password counter ([lockKey]) on every wrong password;
     * [login] 429s once the counter reaches [IdentityProperties.loginLockoutMaxAttempts],
     * and a successful match deletes it. The counter carries a sliding TTL
     * of [IdentityProperties.loginLockoutWindowSec], so the lock persists as
     * long as failures continue and clears on its own after a quiet window.
     */
    private fun recordLoginFailure(lockKey: String) {
        val count = redis.opsForValue().increment(lockKey)
        redis.expire(lockKey, props.loginLockoutWindowSec, TimeUnit.SECONDS)
        log.info("login failure recorded ({} in window) for {}", count, lockKey)
    }

    private fun digest(raw: String): String {
        val d = MessageDigest.getInstance("SHA-256")
        return d.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Second factor for FIRM_ADMIN users who hit the MFA gate during login. */
    fun verifyMfa(email: String, code: String, mfaToken: String): TokenPair {
        binder.bindAuthEmail(email)
        try {
            val user = userRepository.findByEmailAndDeletedAtIsNull(email)
                ?: throw IllegalArgumentException("Invalid credentials")
            binder.bindTenant(user.tenantId.toString())

            if (user.status == "SUSPENDED") {
                throw IllegalStateException("Account suspended")
            }

            // Validate the MFA challenge token (issued by tokenService.issueMfaChallenge).
            val claims = jwtService.parse(mfaToken)
                ?: throw IllegalArgumentException("Invalid MFA challenge token")
            if (claims.subject != user.id.toString() || claims.getClaim("purpose").asString() != "mfa_challenge") {
                throw IllegalArgumentException("Invalid MFA challenge token")
            }

            // TOTP verification (stub: production uses a TOTP library against user.mfaSecret).
            // For the MVP, the OTP store doubles as the MFA code store.
            if (!otpService.verifyLoginCode(user.email, code)) {
                auditService.record(
                    tenantId = user.tenantId,
                    firmId = user.firmId,
                    action = AuditService.Actions.LOGIN_FAILED,
                    resourceType = AuditService.Resources.USER,
                    actorUserId = user.id,
                    details = """{"reason":"mfa_bad_code"}"""
                )
                throw IllegalArgumentException("Invalid or expired MFA code")
            }

            val role = user.roleId?.let { roleRepository.findByIdAndFirmId(it, user.firmId) }
                ?: roleRepository.findByFirmIdAndNameAndIsSystemTrue(user.firmId, "FIRM_ADMIN")
                ?: throw IllegalStateException("No role assigned")

            user.lastLoginAt = Instant.now()
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.LOGIN_SUCCESS,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"role":"${role.name}","method":"mfa"}"""
            )

            return tokenService.issue(user, user.firmId, role)
        } finally {
            binder.clear()
        }
    }

    /** Enable MFA for the calling FIRM_ADMIN (sets mfaEnabled, stores secret stub). */
    fun enableMfa(userId: UUID): Map<String, String> {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            if (user.mfaEnabled) {
                throw IllegalStateException("MFA is already enabled")
            }

            user.mfaEnabled = true
            // In production: generate a real TOTP secret via a library; the MVP stores
            // a sentinel and the OTP code path acts as the second factor.
            user.mfaSecret = "mfa:${user.id}"
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.MFA_ENFORCED,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"action":"enabled"}"""
            )

            return mapOf(
                "status" to "enabled",
                "message" to "MFA enabled. Use the login-code flow as your second factor."
            )
        } finally {
            binder.clear()
        }
    }

    /** Disable MFA (requires current password proof in the controller). */
    fun disableMfa(userId: UUID) {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            if (!user.mfaEnabled) {
                throw IllegalStateException("MFA is not enabled")
            }

            user.mfaEnabled = false
            user.mfaSecret = null
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.MFA_ENFORCED,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"action":"disabled"}"""
            )
        } finally {
            binder.clear()
        }
    }

    // ── Email-code sign-in (the "Enter Email → Verify Code" flow) ─────────
    fun sendLoginCode(email: String): String {
        binder.bindAuthEmail(email)
        try {
            val user = userRepository.findByEmailAndDeletedAtIsNull(email)
                ?: throw IllegalArgumentException("No account found for this email")
            binder.bindTenant(user.tenantId.toString())
            if (user.status == "SUSPENDED") {
                throw IllegalStateException("Account suspended")
            }
            when (user.status) {
                "PENDING_APPROVAL" ->
                    throw IllegalStateException("Your account is awaiting approval by your Firm Admin")
                "REJECTED" ->
                    throw IllegalStateException("Your invitation was rejected by your Firm Admin")
            }
            val code = otpService.generateLoginCode(user.email)
            // Deliver by email (the sign-in / MFA second factor). When no
            // SMTP sender is configured this is a no-op and the dev-only
            // `debugCode` response field is the fallback.
            deliverOtpEmail(
                to = user.email,
                subject = "Your Haawks Decloud sign-in code",
                body = """
                    |Your Haawks Decloud sign-in code is: $code
                    |
                    |It expires in 5 minutes. If you didn't request this, you can ignore this email.
                """.trimMargin()
            )
            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.LOGIN_CODE_SENT,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id
            )
            return code
        } finally {
            binder.clear()
        }
    }

    fun verifyLoginCode(email: String, code: String): TokenPair {
        binder.bindAuthEmail(email)
        try {
            val user = userRepository.findByEmailAndDeletedAtIsNull(email)
                ?: throw IllegalArgumentException("No account found for this email")
            binder.bindTenant(user.tenantId.toString())
            if (user.status == "SUSPENDED") {
                throw IllegalStateException("Account suspended")
            }
            when (user.status) {
                "PENDING_APPROVAL" ->
                    throw IllegalStateException("Your account is awaiting approval by your Firm Admin")
                "REJECTED" ->
                    throw IllegalStateException("Your invitation was rejected by your Firm Admin")
            }
            if (!otpService.verifyLoginCode(user.email, code)) {
                auditService.record(
                    tenantId = user.tenantId,
                    firmId = user.firmId,
                    action = AuditService.Actions.LOGIN_CODE_INVALID,
                    resourceType = AuditService.Resources.USER,
                    actorUserId = user.id,
                    details = """{"reason":"mismatch_or_expired"}"""
                )
                throw IllegalArgumentException("Invalid or expired code")
            }

            val role = user.roleId?.let { roleRepository.findByIdAndFirmId(it, user.firmId) }
                ?: roleRepository.findByFirmIdAndNameAndIsSystemTrue(user.firmId, "FIRM_ADMIN")
                ?: throw IllegalStateException("No role assigned")

            user.lastLoginAt = Instant.now()
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.LOGIN_SUCCESS,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"role":"${role.name}","method":"login_code"}"""
            )

            return tokenService.issue(user, user.firmId, role)
        } finally {
            binder.clear()
        }
    }

    fun refresh(request: RefreshRequest): TokenPair {
        binder.bindAuthSessionHash(hash(request.refreshToken))
        try {
            val session = sessionRepository.findByTokenHash(hash(request.refreshToken))
                ?: throw IllegalArgumentException("Invalid refresh token")

            if (session.revokedAt != null) {
                throw IllegalArgumentException("Refresh token revoked")
            }
            if (session.expiresAt.isBefore(Instant.now())) {
                throw IllegalArgumentException("Refresh token expired")
            }

            // Step 2: the user is looked up by id through the auth_user_id
            // exception, then the tenant context is promoted for the
            // remaining DB work (role lookup, session rotation, audit, issue).
            binder.bindAuthUserId(session.userId.toString())
            val user = userRepository.findById(session.userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            val role = user.roleId?.let { roleRepository.findByIdAndFirmId(it, user.firmId) }
                ?: throw IllegalStateException("Role not found")

            sessionRepository.delete(session)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.REFRESH_ROTATED,
                resourceType = AuditService.Resources.SESSION,
                actorUserId = user.id,
                resourceId = user.id
            )

            return tokenService.issue(user, user.firmId, role)
        } finally {
            binder.clear()
        }
    }

    fun logout(userId: UUID, refreshToken: String) {
        binder.bindAuthUserId(userId.toString())
        binder.bindAuthSessionHash(hash(refreshToken))
        try {
            tokenService.revoke(refreshToken)
            val revoked = sessionRepository.revokeAllForUser(userId, Instant.now())

            // audit_events has NOT NULL FKs to tenants/firms, so only record when the
            // user (and therefore their tenant/firm) still exists.
            val user = userRepository.findById(userId).orElse(null) ?: return
            binder.bindTenant(user.tenantId.toString())
            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.LOGOUT,
                resourceType = AuditService.Resources.SESSION,
                actorUserId = userId,
                details = """{"revoked_sessions":$revoked}"""
            )
        } finally {
            binder.clear()
        }
    }

    // ── Account activation (PENDING → ACTIVE) ─────────────────────────────
    /**
     * Issues an email activation code for a PENDING user. In production this
     * goes out via the email provider; the MVP surfaces the code through the
     * debug flag on the controller so the flow is end-to-end testable.
     */
    fun sendEmailActivation(userId: UUID): ActivationCode {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())
            // PENDING: fresh signup awaiting activation
            // ACCEPTED: invitation-accepted, pending email verification before ACTIVE
            // PENDING_APPROVAL: still awaiting Firm Admin approval — skip activation
            if (user.status != "PENDING" && user.status != "ACCEPTED") {
                throw IllegalStateException("Account is not pending activation")
            }
            val code = otpService.generateEmail(user.email)
            // Email the activation code (PENDING → ACTIVE). No-op when the
            // SMTP sender is unconfigured; the controller's dev-only
            // `debugCode` field is the fallback then.
            deliverOtpEmail(
                to = user.email,
                subject = "Activate your Haawks Decloud account",
                body = """
                    |Your Haawks Decloud activation code is: $code
                    |
                    |It expires in 5 minutes. Enter it in the workspace to activate your account.
                """.trimMargin()
            )
            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.EMAIL_CODE_SENT,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id
            )
            return ActivationCode(userEmail = user.email, code = code)
        } finally {
            binder.clear()
        }
    }

    // ── Public onboarding verification (no auth required) ───────────────────

    /** Send a verification code to an email (for onboarding flow). */
    @org.springframework.transaction.annotation.Transactional
    fun sendOnboardingVerification(email: String): OnboardingVerificationResult {
        val normalized = email.lowercase()
        val user = userRepository.findByEmailAndDeletedAtIsNull(normalized)
            ?: throw IllegalArgumentException("No account found for this email")
        binder.bindTenant(user.tenantId.toString())

        if (user.status != "ACCEPTED") {
            throw IllegalStateException("Account is not awaiting email verification")
        }

        val code = otpService.generateEmail(user.email)
        deliverOtpEmail(
            to = user.email,
            subject = "Verify your Haawks Decloud account",
            body = """
                |Welcome to Haawks Decloud!
                |
                |Your verification code is: $code
                |
                |Enter this code to activate your account. It expires in 5 minutes.
            """.trimMargin()
        )

        auditService.record(
            tenantId = user.tenantId,
            firmId = user.firmId,
            action = AuditService.Actions.EMAIL_CODE_SENT,
            resourceType = AuditService.Resources.USER,
            actorUserId = user.id,
            resourceId = user.id
        )

        return OnboardingVerificationResult(userEmail = user.email, masked = maskEmail(user.email))
    }

    /** Verify email code during onboarding (public, no auth). */
    @org.springframework.transaction.annotation.Transactional
    fun verifyOnboardingEmail(email: String, code: String): User {
        val normalized = email.lowercase()
        val user = userRepository.findByEmailAndDeletedAtIsNull(normalized)
            ?: throw IllegalArgumentException("No account found for this email")
        binder.bindTenant(user.tenantId.toString())

        if (!otpService.verifyEmail(user.email, code)) {
            throw IllegalArgumentException("Invalid or expired verification code")
        }

        user.emailVerified = true
        user.status = "ACTIVE"
        user.updatedAt = Instant.now()
        userRepository.save(user)

        auditService.record(
            tenantId = user.tenantId,
            firmId = user.firmId,
            action = AuditService.Actions.EMAIL_VERIFIED,
            resourceType = AuditService.Resources.USER,
            actorUserId = user.id,
            resourceId = user.id,
            details = """{"status":"ACTIVE","activated":true,"via":"onboarding"}"""
        )

        return user
    }

    /**
     * Email-verification (OTP module) PostgreSQL update: mark the address
     * verified. For PENDING users this also flips the account ACTIVE; for
     * ACCEPTED users (invitation-accepted, pending email verification) it
     * also flips to ACTIVE; for PENDING_APPROVAL users the email_verified
     * flag is set but the status stays held — the Firm Admin approval gate
     * (core-app team.member_approved → ACTIVE) is a separate flow and must
     * keep running before a new member activates.
     */
    fun markEmailVerified(email: String): User {
        binder.bindAuthEmail(email)
        try {
            val user = userRepository.findByEmailAndDeletedAtIsNull(email)
                ?: throw IllegalArgumentException("No account found for this email")
            binder.bindTenant(user.tenantId.toString())

            user.emailVerified = true
            val activated = user.status == "PENDING" || user.status == "ACCEPTED"
            if (activated) user.status = "ACTIVE"
            user.updatedAt = Instant.now()
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.EMAIL_VERIFIED,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"status":"${user.status}","activated":$activated,"via":"otp"}"""
            )
            return user
        } finally {
            binder.clear()
        }
    }

    /** Verifies the code, flips the user ACTIVE, and marks email verified. */
    fun verifyEmail(userId: UUID, code: String): User {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            if (!otpService.verifyEmail(user.email, code)) {
                throw IllegalArgumentException("Invalid or expired activation code")
            }

            user.emailVerified = true
            user.status = "ACTIVE"
            user.updatedAt = Instant.now()
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.EMAIL_VERIFIED,
                resourceType = AuditService.Resources.USER,
                actorUserId = user.id,
                resourceId = user.id,
                details = """{"status":"ACTIVE"}"""
            )
            return user
        } finally {
            binder.clear()
        }
    }

    // ── Password management ───────────────────────────────────────────────
    /** Self-service: change password with current-password proof. */
    fun changePassword(userId: UUID, currentPassword: String, newPassword: String) {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            if (user.passwordHash == null || !passwordEncoder.matches(currentPassword, user.passwordHash)) {
                throw IllegalArgumentException("Current password is incorrect")
            }

            user.passwordHash = passwordEncoder.encode(newPassword)
            user.updatedAt = Instant.now()
            userRepository.save(user)

            // Invalidate all refresh sessions so other devices re-authenticate.
            val revoked = sessionRepository.revokeAllForUser(userId, Instant.now())
            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.PASSWORD_CHANGED,
                resourceType = AuditService.Resources.USER,
                actorUserId = userId,
                resourceId = userId,
                details = """{"revoked_sessions":$revoked}"""
            )
        } finally {
            binder.clear()
        }
    }

    /** Admin-invite hand-off: set a user's password without current-password
     *  proof (caller already has user:manage on the core-app side). Used to
     *  hand invited members their first sign-in credentials. */
    fun resetPassword(userId: UUID, newPassword: String, actorUserId: UUID) {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            user.passwordHash = passwordEncoder.encode(newPassword)
            user.updatedAt = Instant.now()
            userRepository.save(user)

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.PASSWORD_RESET,
                resourceType = AuditService.Resources.USER,
                actorUserId = actorUserId,
                resourceId = userId
            )
        } finally {
            binder.clear()
        }
    }

    /** Dev-only: complete temp-password onboarding by setting a permanent password.
     *  The caller must present a temp-password challenge JWT, so no current-password
     *  proof is needed. Clears the mustChangePassword flag and tempPasswordHash. */
    fun forcePasswordChange(userId: UUID, newPassword: String) {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())

            if (!user.mustChangePassword) {
                throw IllegalStateException("Password change is not required for this account")
            }

            user.passwordHash = passwordEncoder.encode(newPassword)
            user.mustChangePassword = false
            user.tempPasswordHash = null
            user.updatedAt = Instant.now()
            userRepository.save(user)

            // Dev-only: clean up the Redis onboarding record.
            redis.delete("identity:temp-password:$userId")

            val revoked = sessionRepository.revokeAllForUser(userId, Instant.now())
            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.PASSWORD_CHANGED,
                resourceType = AuditService.Resources.USER,
                actorUserId = userId,
                resourceId = userId,
                details = """{"reason":"forced_temp_password_change","revoked_sessions":$revoked}"""
            )
        } finally {
            binder.clear()
        }
    }

    /**
     * Dev-only: validate a plaintext password against the stored temp password.
     * Checks Redis first (identity:temp-password:<userId> JSON record), then
     * falls back to the user.temp_password_hash column (legacy production path).
     */
    private fun validateTempPassword(plaintext: String, user: User): Boolean {
        val redisKey = "identity:temp-password:${user.id}"
        val raw = redis.opsForValue().get(redisKey)
        if (raw != null) {
            try {
                val node = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
                    .readTree(raw)
                val hash = node.get("tempPasswordHash")?.asText()
                if (!hash.isNullOrBlank() && passwordEncoder.matches(plaintext, hash)) {
                    return true
                }
            } catch (_: Exception) {
                // Malformed Redis record — fall through to column check.
            }
        }
        // Fallback: PostgreSQL temp_password_hash column.
        return user.tempPasswordHash != null && passwordEncoder.matches(plaintext, user.tempPasswordHash)
    }

    /** "Sign out everywhere": revoke every active refresh session for a user. */
    fun revokeAllSessions(userId: UUID): Int {
        binder.bindAuthUserId(userId.toString())
        try {
            val user = userRepository.findById(userId)
                .orElseThrow { IllegalArgumentException("User not found") }
            binder.bindTenant(user.tenantId.toString())
            val revoked = sessionRepository.revokeAllForUser(userId, Instant.now())

            auditService.record(
                tenantId = user.tenantId,
                firmId = user.firmId,
                action = AuditService.Actions.SESSIONS_REVOKED,
                resourceType = AuditService.Resources.SESSION,
                actorUserId = userId,
                details = """{"revoked_sessions":$revoked}"""
            )
            return revoked
        } finally {
            binder.clear()
        }
    }

    /**
     * The tenants registry is otherwise unprovisioned in the MVP, and firms/audit rows
     * carry NOT NULL FKs to it. Create the registry row on first firm registration so
     * those FKs resolve. Idempotent: a pre-existing tenant is left untouched.
     */
    private fun ensureTenant(tenantId: UUID, firmName: String) {
        if (tenantRepository.findById(tenantId).isPresent) return
        val base = firmName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "tenant" }
        val schemaName = "${base}_${tenantId}".lowercase()
        tenantRepository.save(
            Tenant(
                id = tenantId,
                schemaName = schemaName,
                firmName = firmName
            )
        )
    }

    private fun hash(raw: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
}

private val onboardingFields = setOf(
    "Trading name", "Registered address", "Business email", "Phone", "Website", "Billing contact",
    "AML supervisor", "Membership / registration number", "Type of firm", "ACSP registration",
    "Full name", "Job title", "Mobile number", "Number of staff", "Approximate number of clients", "services"
)

data class RegisterRequest(
    val tenantId: UUID,
    val firmName: String,
    val companyNumber: String? = null,
    val adminEmail: String,
    val adminPassword: String,
    val city: String? = null,
    val postcode: String? = null,
    val country: String? = null,
    val onboardingProfile: Map<String, String>? = null
)

data class LoginRequest(
    val email: String,
    val password: String
)

data class RefreshRequest(
    val refreshToken: String
)

data class AuthResponse(
    val firmId: UUID,
    val userId: UUID,
    val roleId: UUID,
    val message: String
)

/** The email activation code pair — email for display/masking, code for the flow. */
data class ActivationCode(
    val userEmail: String,
    val code: String
)

/** Result of sending onboarding verification code. */
data class OnboardingVerificationResult(
    val userEmail: String,
    val masked: String
)

/** Mask an email for display (a***@example.com). */
private fun maskEmail(email: String): String {
    val parts = email.split("@")
    if (parts.size != 2) return email
    return "${parts[0].take(1)}***@${parts[1]}"
}
