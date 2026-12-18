package com.haawks.identity.service

import com.haawks.identity.config.IdentityProperties
import com.haawks.identity.domain.Firm
import com.haawks.identity.domain.Role
import com.haawks.identity.domain.Session
import com.haawks.identity.domain.User
import com.haawks.identity.repository.FirmRepository
import com.haawks.identity.repository.RoleRepository
import com.haawks.identity.repository.SessionRepository
import com.haawks.identity.repository.TenantRepository
import com.haawks.identity.repository.UserRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuthServiceTest {

    private val userRepo = mockk<UserRepository>()
    private val firmRepo = mockk<FirmRepository>()
    private val roleRepo = mockk<RoleRepository>()
    private val jwtService = mockk<JwtService>()
    private val tokenService = mockk<TokenService>()
    private val otpService = mockk<OtpService>()
    private val redis = mockk<StringRedisTemplate>()
    private val valueOps = mockk<org.springframework.data.redis.core.ValueOperations<String, String>>()
    private val sessionRepo = mockk<SessionRepository>()
    private val props = mockk<IdentityProperties>()
    private val auditService = mockk<AuditService>(relaxed = true)
    private val tenantRepo = mockk<TenantRepository>()
    private val binder = mockk<TenantContextBinder>(relaxed = true)
    private val otpEmailSender = mockk<com.haawks.identity.email.OtpEmailSender>(relaxed = true)

    private val tenantId = UUID.randomUUID()
    private val firmId = UUID.randomUUID()
    private val roleId = UUID.randomUUID()
    private val userId = UUID.randomUUID()

    private val session = Session(
        id = UUID.randomUUID(),
        userId = userId,
        tokenHash = "abc123",
        expiresAt = Instant.now().plusSeconds(3600)
    )

    private val adminRole = Role(
        id = roleId,
        firmId = firmId,
        name = "ADMIN",
        permissions = "[\"*\"]",
        isSystem = true
    )

    private val service = AuthService(
        userRepo, firmRepo, roleRepo, jwtService, tokenService, otpService,
        redis, props, sessionRepo, auditService, tenantRepo, binder, otpEmailSender
    )

    /** A10: stub the Redis-backed sign-in-lockout interactions that `login`
     *  now performs. [existing] is the current counter value (null = none).
     *  Over-stubbing is safe — each test only exercises a subset. */
    private fun stubLoginLockout(existing: String?, lockWindowSec: Long = 900, maxAttempts: Int = 5) {
        every { redis.opsForValue() } returns valueOps
        every { valueOps.get(any()) } returns existing
        every { valueOps.increment(any()) } returns 1L
        every { redis.expire(any<String>(), lockWindowSec, TimeUnit.SECONDS) } returns true
        every { redis.delete(any<String>()) } returns true
        every { props.loginLockoutWindowSec } returns lockWindowSec
        every { props.loginLockoutMaxAttempts } returns maxAttempts
    }

    private fun adminUser(passwordHash: String? = null, status: String = "ACTIVE") =
        User(
            id = userId,
            tenantId = tenantId,
            firmId = firmId,
            email = "admin@acme.com",
            passwordHash = passwordHash,
            roleId = roleId,
            status = status
        )

    @Test
    fun `register creates firm and admin user`() {
        val userSlot = slot<User>()
        every { firmRepo.findByTenantIdAndNameAndDeletedAtIsNull(tenantId, "Acme Ltd") } returns null
        every { tenantRepo.findById(tenantId) } returns Optional.empty()
        every { tenantRepo.save(any()) } answers { firstArg() }
        every { firmRepo.save(any()) } returns
            Firm(id = firmId, tenantId = tenantId, name = "Acme Ltd", email = "admin@acme.com")
        every { roleRepo.save(any()) } returns adminRole
        every { userRepo.save(capture(userSlot)) } answers { userSlot.captured }

        val result = service.register(
            RegisterRequest(
                tenantId = tenantId,
                firmName = "Acme Ltd",
                adminEmail = "admin@acme.com",
                adminPassword = "SecurePass123!"
            )
        )

        assertEquals(firmId, result.firmId)
        assertEquals(userSlot.captured.id, result.userId)
        assertEquals(roleId, result.roleId)
        assertEquals("Firm and admin user created. Verify your email to activate.", result.message)
        verify(exactly = 1) { firmRepo.save(any()) }
        verify(exactly = 1) { roleRepo.save(any()) }
        verify(exactly = 1) { userRepo.save(any()) }
        verify(exactly = 1) {
            auditService.record(
                any(), any(), AuditService.Actions.ACCOUNT_CREATED,
                any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `register rejects duplicate firm for same tenant`() {
        every { firmRepo.findByTenantIdAndNameAndDeletedAtIsNull(tenantId, "Acme Ltd") } returns
            Firm(id = UUID.randomUUID(), tenantId = tenantId, name = "Acme Ltd")

        val ex = assertFailsWith<IllegalArgumentException> {
            service.register(
                RegisterRequest(tenantId = tenantId, firmName = "Acme Ltd", adminEmail = "a@b.com", adminPassword = "pass")
            )
        }
        assertEquals("Firm already exists for this tenant", ex.message)
        verify(exactly = 0) { firmRepo.save(any()) }
    }

    @Test
    fun `register stores the admin password hash`() {
        val userSlot = slot<User>()
        val tenantSlot = slot<com.haawks.identity.domain.Tenant>()
        every { firmRepo.findByTenantIdAndNameAndDeletedAtIsNull(tenantId, "Acme Ltd") } returns null
        every { tenantRepo.findById(tenantId) } returns Optional.empty()
        every { tenantRepo.save(capture(tenantSlot)) } answers { tenantSlot.captured }
        every { firmRepo.save(any()) } returns
            Firm(id = firmId, tenantId = tenantId, name = "Acme Ltd", email = "admin@acme.com")
        every { roleRepo.save(any()) } returns adminRole
        every { userRepo.save(capture(userSlot)) } answers { userSlot.captured }

        service.register(
            RegisterRequest(
                tenantId = tenantId,
                firmName = "Acme Ltd",
                adminEmail = "admin@acme.com",
                adminPassword = "SecurePass123!"
            )
        )

        val savedUser = userSlot.captured
        assertNotNull(savedUser.passwordHash, "admin password must be persisted so the firm can sign in")
        assertTrue(BCryptPasswordEncoder().matches("SecurePass123!", savedUser.passwordHash!!))

        // Tenant registry row is provisioned so the firm/audit FKs resolve on real Postgres.
        assertEquals(tenantId, tenantSlot.captured.id)
        assertEquals("Acme Ltd", tenantSlot.captured.firmName)
    }

    @Test
    fun `register does not re-create an existing tenant`() {
        every { firmRepo.findByTenantIdAndNameAndDeletedAtIsNull(tenantId, "Acme Ltd") } returns null
        every { tenantRepo.findById(tenantId) } returns
            Optional.of(com.haawks.identity.domain.Tenant(id = tenantId, schemaName = "acme", firmName = "Acme Ltd"))
        every { firmRepo.save(any()) } returns
            Firm(id = firmId, tenantId = tenantId, name = "Acme Ltd", email = "admin@acme.com")
        every { roleRepo.save(any()) } returns adminRole
        every { userRepo.save(any()) } answers { firstArg() }

        service.register(
            RegisterRequest(tenantId = tenantId, firmName = "Acme Ltd", adminEmail = "a@b.com", adminPassword = "x")
        )

        verify(exactly = 0) { tenantRepo.save(any()) }
    }

    @Test
    fun `register with duplicate firm skips tenant provisioning`() {
        every { firmRepo.findByTenantIdAndNameAndDeletedAtIsNull(tenantId, "Acme Ltd") } returns
            Firm(id = UUID.randomUUID(), tenantId = tenantId, name = "Acme Ltd")

        assertFailsWith<IllegalArgumentException> {
            service.register(
                RegisterRequest(tenantId = tenantId, firmName = "Acme Ltd", adminEmail = "a@b.com", adminPassword = "pass")
            )
        }
        verify(exactly = 0) { tenantRepo.save(any()) }
    }

    @Test
    fun `login with valid credentials returns token`() {
        val user = adminUser(passwordHash = BCryptPasswordEncoder().encode("password123"))
        val pair = TokenPair(
            "acc", "ref", 86400,
            UserInfo(userId, "a@b.com", null, null, roleId, "ADMIN", "[\"*\"]", "ACTIVE", firmId, tenantId)
        )

        every { userRepo.findByEmailAndDeletedAtIsNull("admin@acme.com") } returns user
        every { roleRepo.findByIdAndFirmId(roleId, firmId) } returns adminRole
        every { userRepo.save(any()) } answers { firstArg() }
        every { tokenService.issue(user, firmId, adminRole) } returns pair
        stubLoginLockout(null)

        val result = service.login(LoginRequest("admin@acme.com", "password123"))
        assertEquals("acc", result.accessToken)
        verify(exactly = 1) { userRepo.save(any()) }
        verify(exactly = 1) {
            auditService.record(
                any(), any(), AuditService.Actions.LOGIN_SUCCESS,
                any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `login with wrong password throws 401`() {
        val user = adminUser(passwordHash = BCryptPasswordEncoder().encode("correctpassword"))
        every { userRepo.findByEmailAndDeletedAtIsNull("admin@acme.com") } returns user
        stubLoginLockout(null)

        val ex = assertFailsWith<IllegalArgumentException> {
            service.login(LoginRequest("admin@acme.com", "wrongpassword"))
        }
        assertEquals("Invalid credentials", ex.message)
        verify(exactly = 1) { valueOps.increment(any()) }  // A10: failure counted
        verify(exactly = 0) { tokenService.issue(any(), any(), any()) }
        verify(exactly = 1) {
            auditService.record(
                any(), any(), AuditService.Actions.LOGIN_FAILED,
                any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `login with suspended account throws`() {
        val user = adminUser(status = "SUSPENDED")
        every { userRepo.findByEmailAndDeletedAtIsNull("bad@test.com") } returns user
        stubLoginLockout(null)

        val ex = assertFailsWith<IllegalStateException> {
            service.login(LoginRequest("bad@test.com", "pass"))
        }
        assertEquals("Account suspended", ex.message)
        verify(exactly = 1) {
            auditService.record(
                any(), any(), AuditService.Actions.LOGIN_FAILED,
                any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `A10 — a user past the failed-password budget is 429-locked before credential check`() {
        stubLoginLockout(existing = "5")  // at the max → locked

        val ex = assertFailsWith<RateLimitedException> {
            service.login(LoginRequest("admin@acme.com", "password123"))
        }
        assertTrue(ex.message!!.contains("Too many sign-in attempts"))
        // Locked out BEFORE the DB credential check — no user lookup at all.
        verify(exactly = 0) { userRepo.findByEmailAndDeletedAtIsNull(any()) }
        verify(exactly = 0) { tokenService.issue(any(), any(), any()) }
    }

    @Test
    fun `A10 — under the budget, a wrong password increments the counter without locking`() {
        stubLoginLockout(existing = "2")  // 2 < 5 → still allowed to try

        val user = adminUser(passwordHash = BCryptPasswordEncoder().encode("correctpassword"))
        every { userRepo.findByEmailAndDeletedAtIsNull("admin@acme.com") } returns user

        assertFailsWith<IllegalArgumentException> {
            service.login(LoginRequest("admin@acme.com", "wrongpassword"))
        }
        verify(exactly = 1) { valueOps.increment(any()) }
        verify(exactly = 0) { tokenService.issue(any(), any(), any()) }
    }

    @Test
    fun `refresh rotates token and deletes old session`() {
        val pair = TokenPair(
            "new-acc", "new-ref", 86400,
            UserInfo(userId, "r@t.com", null, null, roleId, "ADMIN", "[\"*\"]", "ACTIVE", firmId, tenantId)
        )

        every { sessionRepo.findByTokenHash(any()) } returns session
        every { userRepo.findById(userId) } returns Optional.of(adminUser())
        every { roleRepo.findByIdAndFirmId(roleId, firmId) } returns adminRole
        every { sessionRepo.delete(session) } returns Unit
        every { tokenService.issue(any(), any(), any()) } returns pair

        val result = service.refresh(RefreshRequest("my-refresh-token"))

        assertEquals("new-acc", result.accessToken)
        verify(exactly = 1) { sessionRepo.delete(session) }
        verify(exactly = 1) {
            auditService.record(
                any(), any(), AuditService.Actions.REFRESH_ROTATED,
                any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `refresh rejects expired token`() {
        val expiredSession = session.copy(expiresAt = Instant.now().minusSeconds(10))
        every { sessionRepo.findByTokenHash(any()) } returns expiredSession

        val ex = assertFailsWith<IllegalArgumentException> {
            service.refresh(RefreshRequest("any-token"))
        }
        assertEquals("Refresh token expired", ex.message)
    }

    @Test
    fun `refresh rejects revoked token`() {
        val revoked = session.copy(revokedAt = Instant.now())
        every { sessionRepo.findByTokenHash(any()) } returns revoked

        val ex = assertFailsWith<IllegalArgumentException> {
            service.refresh(RefreshRequest("any-token"))
        }
        assertEquals("Refresh token revoked", ex.message)
    }

    @Test
    fun `logout revokes token and clears sessions`() {
        every { tokenService.revoke("refresh-token") } returns Unit
        every { sessionRepo.revokeAllForUser(userId, any()) } returns 2
        every { userRepo.findById(userId) } returns Optional.of(adminUser())

        service.logout(userId, "refresh-token")

        verify(exactly = 1) { tokenService.revoke("refresh-token") }
        verify(exactly = 1) { sessionRepo.revokeAllForUser(userId, any()) }
        verify(exactly = 1) {
            auditService.record(
                any(), any(), AuditService.Actions.LOGOUT,
                any(), any(), any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `logout for unknown user skips audit but still revokes sessions`() {
        every { tokenService.revoke("refresh-token") } returns Unit
        every { sessionRepo.revokeAllForUser(userId, any()) } returns 0
        every { userRepo.findById(userId) } returns Optional.empty()

        service.logout(userId, "refresh-token")

        verify(exactly = 1) { sessionRepo.revokeAllForUser(userId, any()) }
        verify(exactly = 0) {
            auditService.record(
                any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any()
            )
        }
    }
}
