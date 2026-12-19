package com.nexora.core.service

import com.nexora.core.domain.ClientFileGrant
import com.nexora.core.domain.WorkGroupMember
import com.nexora.core.repository.ClientFileGrantRepository
import com.nexora.core.repository.WorkGroupMemberRepository
import com.nexora.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * §406 access acceptance case: a staff member with a direct grant AND a
 * work-group grant limited to Working papers. Removing the direct grant
 * must leave the group grant visible; removing the group grant denies
 * everything.
 */
class ClientFileGrantServiceTest {

    private val grantRepo: ClientFileGrantRepository = mockk()
    private val memberRepo: WorkGroupMemberRepository = mockk()
    private val audit: AuditRecorder = mockk(relaxed = true)
    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)

    private val tenant = "11111111-1111-1111-1111-111111111111"
    private val firm = "22222222-2222-2222-2222-222222222222"
    private val staff = "33333333-3333-3333-3333-333333333333"
    private val admin = "66666666-6666-6666-6666-666666666666"
    private val workingPapers = "44444444-4444-4444-4444-444444444444"
    private val anotherClient = "55555555-5555-5555-5555-555555555555"

    private lateinit var service: ClientFileGrantService

    @BeforeEach
    fun setUp() {
        TenantContext.set(tenant, firm)
        // §407 status gate: hasAccess() now consults the live user-status query
        // (deactivated accounts lose access immediately). Stub it ACTIVE so
        // these grant-model tests stay focused on the two-tier access logic.
        // All args explicitly typed: untyped any() breaks overload inference
        // on NamedParameterJdbcTemplate's Java-generic query().
        every {
            jdbc.query(
                any<String>(),
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf("ACTIVE")
        service = ClientFileGrantService(grantRepo, memberRepo, audit, jdbc)
    }

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun directGrant(clientFileId: UUID, permission: String = "read", expiresAt: Instant? = null) =
        ClientFileGrant(
            tenantId = UUID.fromString(tenant),
            firmId = UUID.fromString(firm),
            userId = UUID.fromString(staff),
            clientFileId = clientFileId,
            permission = permission,
            expiresAt = expiresAt
        )

    private fun groupGrant(clientFileId: UUID, permission: String = "read") =
        WorkGroupMember(
            tenantId = UUID.fromString(tenant),
            firmId = UUID.fromString(firm),
            workGroupId = UUID.randomUUID(),
            userId = UUID.fromString(staff),
            clientFileId = clientFileId,
            permission = permission
        )

    @Test
    fun `direct grant gives access`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            listOf(directGrant(UUID.fromString(workingPapers)))
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns emptyList()

        assertTrue(service.hasAccess(staff, workingPapers, "read"))
    }

    @Test
    fun `acceptance case — remove direct grant, group grant still gives access`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            emptyList()
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns
            listOf(groupGrant(UUID.fromString(workingPapers)))

        assertTrue(service.hasAccess(staff, workingPapers, "read"))
    }

    @Test
    fun `acceptance case — remove group grant too, deny access to files`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            emptyList()
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns emptyList()

        assertFalse(service.hasAccess(staff, workingPapers, "read"))
    }

    @Test
    fun `staff with no grant sees nothing`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            emptyList()
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns emptyList()

        assertFalse(service.hasAccess(staff, anotherClient, "read"))
    }

    @Test
    fun `write grant covers read requirement`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            listOf(directGrant(UUID.fromString(workingPapers), permission = "write"))
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns emptyList()

        assertTrue(service.hasAccess(staff, workingPapers, "read"))
    }

    @Test
    fun `expired grant does not grant access`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            listOf(directGrant(UUID.fromString(workingPapers), expiresAt = Instant.now().minusSeconds(3600)))
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns emptyList()

        assertFalse(service.hasAccess(staff, workingPapers, "read"))
    }

    @Test
    fun `listEffectiveGrants merges direct and group sources`() {
        every { grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any()) } returns
            listOf(directGrant(UUID.fromString(anotherClient)))
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), any(), any()) } returns
            listOf(groupGrant(UUID.fromString(workingPapers)))

        val effective = service.listEffectiveGrants(staff)
        assertTrue(effective.size == 2)
        assertTrue(effective.any { it["type"] == "direct" && it["clientFileId"] == anotherClient })
        assertTrue(effective.any { it["type"] == "work_group" && it["clientFileId"] == workingPapers })
    }

    // ── updateDirectPermission (independent Read/Write levels, idempotent) ──

    @Test
    fun `no live grant - write creates the grant row and seals an update event`() {
        every {
            grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any(), any())
        } returns emptyList()
        every { grantRepo.save(any<ClientFileGrant>()) } answers { firstArg() }

        val saved = service.updateDirectPermission(staff, workingPapers, "write", admin)

        assertEquals("write", saved?.permission)
        assertEquals(UUID.fromString(workingPapers), saved?.clientFileId)
        assertEquals(UUID.fromString(staff), saved?.userId)
        verify { grantRepo.save(any<ClientFileGrant>()) }
    }

    @Test
    fun `already at the requested level - no-op with no audit event`() {
        val live = directGrant(UUID.fromString(workingPapers), permission = "read")
        every {
            grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any(), any())
        } returns listOf(live)

        val result = service.updateDirectPermission(staff, workingPapers, "read", admin)

        assertEquals(live, result)
        verify(exactly = 0) { audit.record(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `read grant demoted to none - row revoked, no insert, update event sealed`() {
        val live = directGrant(UUID.fromString(workingPapers), permission = "read")
        every {
            grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any(), any())
        } returns listOf(live)
        every { grantRepo.saveAll(any<Iterable<ClientFileGrant>>()) } returns emptyList()

        val result = service.updateDirectPermission(staff, workingPapers, "none", admin)

        assertNull(result)
        assertNotNull(live.revokedAt)
        verify(exactly = 1) { audit.record(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `read grant upgraded to write - row updated in place, no extra rows`() {
        val live = directGrant(UUID.fromString(workingPapers), permission = "read")
        every {
            grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any(), any())
        } returns listOf(live)
        every { grantRepo.save(any<ClientFileGrant>()) } answers { firstArg() }

        val result = service.updateDirectPermission(staff, workingPapers, "write", admin)

        assertEquals("write", live.permission)
        assertEquals("write", result?.permission)
        verify(exactly = 1) { grantRepo.save(any<ClientFileGrant>()) }
        verify(exactly = 1) { audit.record(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `none with nothing live - returns null and seals nothing`() {
        every {
            grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any(), any())
        } returns emptyList()

        val result = service.updateDirectPermission(staff, workingPapers, "none", admin)

        assertNull(result)
        verify(exactly = 0) { audit.record(any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { grantRepo.saveAll(any<Iterable<ClientFileGrant>>()) }
    }

    @Test
    fun `deactivated user - grant set is frozen`() {
        every {
            jdbc.query(
                any<String>(),
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf("SUSPENDED")
        every {
            grantRepo.findByUserIdAndClientFileIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), any(), any(), any())
        } returns emptyList()

        assertThrows<IllegalArgumentException> {
            service.updateDirectPermission(staff, workingPapers, "write", admin)
        }
        verify(exactly = 0) { grantRepo.save(any<ClientFileGrant>()) }
    }

    @Test
    fun `unknown permission word is rejected before any write`() {
        assertThrows<IllegalArgumentException> {
            service.updateDirectPermission(staff, workingPapers, "execute", admin)
        }
        verify(exactly = 0) { grantRepo.save(any<ClientFileGrant>()) }
    }
}
