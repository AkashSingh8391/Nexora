package com.haawks.core.service

import com.haawks.core.domain.ClientFileGrant
import com.haawks.core.dto.AssignClientRequest
import com.haawks.core.repository.ClientFileGrantRepository
import com.haawks.core.repository.WorkGroupMemberRepository
import com.haawks.shared.tenant.TenantContext
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.Optional
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 6: client staff/partner assignment tests.
 *
 * "Assignment" = a write grant on the client's dedicated file, so the tests
 * drive the real [ClientFileGrantService] (stubbed at its repository +
 * JDBC boundary) and a [ClientFileService] whose dedicated-file lookup is
 * stubbed by SQL content.
 */
class ClientAssignmentServiceTest {

    private val jdbc: NamedParameterJdbcTemplate = mockk(relaxed = true)
    private val audit: AuditRecorder = mockk(relaxed = true)

    private val tenantId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
    private val firmId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")
    private val clientId = "550e8400-e29b-41d4-a716-446655440000"
    private val staffId = "11111111-0000-0000-0000-000000000001"
    private val partnerId = "11111111-0000-0000-0000-000000000002"
    private val clientFileId = "22222222-2222-2222-2222-222222222222"

    private val grantRepo = mockk<ClientFileGrantRepository>()
    private val memberRepo = mockk<WorkGroupMemberRepository>()
    private val grantService = ClientFileGrantService(grantRepo, memberRepo, audit, jdbc)

    private val clientFileService = mockk<ClientFileService>()
    private val service = ClientAssignmentService(jdbc, clientFileService, grantService, audit)

    @AfterEach
    fun tearDown() {
        TenantContext.clear()
    }

    private fun withContext() {
        TenantContext.set(tenantId.toString(), firmId.toString())
    }

    // ── Stub helpers (JVM erasure → disambiguate by SQL content) ──────────

    /** User-lookup rows keyed by user id → role; ids missing from the map
     *  produce empty results (unknown / cross-firm user → 404 path). */
    private fun stubUserRows(rows: List<Pair<String, String>>) {
        val byId = rows.associate { it.first to it.second }
        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.users u") },
                any<Map<String, Any>>(),
                any<RowMapper<ClientAssignmentService.UserCheck>>()
            )
        } answers {
            val uid = secondArg<Map<String, Any>>()["uid"] as UUID
            val role = byId[uid.toString()]
            if (role == null) {
                emptyList()
            } else {
                listOf(
                    ClientAssignmentService.UserCheck(
                        userId = uid,
                        name = "User $uid",
                        role = role,
                        rolePermissions = emptyList(),
                        status = "ACTIVE"
                    )
                )
            }
        }
    }

    private fun stubDedicatedFile() {
        every { clientFileService.dedicatedFileIdFor(any()) } returns UUID.fromString(clientFileId)
    }

    /** grantService.grant() internals: no pre-existing grant, save echoes. */
    private fun stubGrantCreateBoundary() {
        every { grantRepo.findByUserIdAndClientFileIdAndRevokedAtIsNull(any(), any()) } returns null
        every { grantRepo.save(any()) } answers { firstArg<ClientFileGrant>() }
    }

    /** listGrantsForUser (the duplicate pre-check in assign). */
    private fun stubPreCheckGrants(existing: List<ClientFileGrant>) {
        every {
            grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), tenantId, firmId)
        } returns existing
    }

    private fun activeGrantFor(userId: String): ClientFileGrant =
        ClientFileGrant(
            tenantId = tenantId,
            firmId = firmId,
            userId = UUID.fromString(userId),
            clientFileId = UUID.fromString(clientFileId),
            permission = "write"
        )

    // ── Assign ──────────────────────────────────────────────────────────────

    @Test
    fun `assign valid staff user`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(emptyList())

        val result = service.assign(clientId, AssignClientRequest(staffId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")

        assertEquals(staffId, result.userId)
        assertEquals("STAFF", result.role)
        assertEquals(clientFileId, result.clientFileId)
        assertEquals("write", result.permission)
        assertNotNull(result.id)
        verify(exactly = 1) {
            grantRepo.save(
                match {
                    it.userId.toString() == staffId &&
                        it.clientFileId.toString() == clientFileId &&
                        it.permission == "write" &&
                        it.revokedAt == null
                }
            )
        }
    }

    @Test
    fun `assign valid partner user`() {
        withContext()
        stubUserRows(listOf(partnerId to "PARTNER"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(emptyList())

        val result = service.assign(clientId, AssignClientRequest(partnerId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")

        assertEquals("PARTNER", result.role)
        verify { audit.record(eq(AuditRecorder.Actions.CLIENT_ASSIGNED), eq("client"), any(), eq("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"), any(), eq(clientId)) }
    }

    @Test
    fun `assign multiple users to the same client`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF", partnerId to "PARTNER"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(emptyList())

        service.assign(clientId, AssignClientRequest(staffId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")
        service.assign(clientId, AssignClientRequest(partnerId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")

        verify(exactly = 2) { grantRepo.save(any()) }
    }

    @Test
    fun `duplicate active assignment is rejected`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(listOf(activeGrantFor(staffId)))

        val ex = runCatching { service.assign(clientId, AssignClientRequest(staffId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is com.haawks.core.exception.ConflictException)
        assertTrue(ex.message!!.contains("already assigned"))
        verify(exactly = 0) { grantRepo.save(any()) }
    }

    @Test
    fun `duplicate assignment race falls back to 409`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF"))
        stubDedicatedFile()
        every { grantRepo.findByUserIdAndClientFileIdAndRevokedAtIsNull(any(), any()) } returns null
        stubPreCheckGrants(emptyList())
        // The check passed, but the INSERT itself conflicts (concurrent assign).
        every { grantRepo.save(any()) } throws DataIntegrityViolationException("duplicate key", null)

        val ex = runCatching { service.assign(clientId, AssignClientRequest(staffId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is com.haawks.core.exception.ConflictException)
    }

    @Test
    fun `invalid user id format is rejected`() {
        withContext()
        val ex = runCatching { service.assign(clientId, AssignClientRequest("not-a-uuid"), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
    }

    @Test
    fun `unknown user is rejected`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF")) // staffId only, not the target
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(emptyList())

        val ex = runCatching { service.assign(clientId, AssignClientRequest(partnerId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is NoSuchElementException)
        assertTrue(ex.message!!.contains("User not found"))
    }

    @Test
    fun `ineligible role is rejected`() {
        withContext()
        stubUserRows(listOf(partnerId to "READ_ONLY"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(emptyList())

        val ex = runCatching { service.assign(clientId, AssignClientRequest(partnerId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is IllegalArgumentException)
        assertTrue(ex.message!!.contains("not eligible"))
    }

    @Test
    fun `cross-firm user assignment is rejected`() {
        withContext()
        // The target user row only exists in ANOTHER firm — the scoped
        // lookup returns nothing → 404 (no cross-tenant existence leak).
        stubUserRows(emptyList())
        stubDedicatedFile()
        stubGrantCreateBoundary()
        stubPreCheckGrants(emptyList())

        val ex = runCatching { service.assign(clientId, AssignClientRequest(partnerId), "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is NoSuchElementException)
    }

    // ── Remove / list ───────────────────────────────────────────────────────

    @Test
    fun `list assignments reflects active grants`() {
        withContext()
        stubDedicatedFile()
        stubUserRows(listOf(staffId to "STAFF"))
        val grant = activeGrantFor(staffId)
        every {
            jdbc.query(
                match { it.contains("granted_at FROM tenant_common.client_file_grants") },
                any<Map<String, Any>>(),
                any<RowMapper<Triple<UUID, UUID, Instant>>>()
            )
        } returns listOf(Triple(grant.id, grant.userId, grant.grantedAt))

        val result = service.list(clientId)

        assertEquals(1, result.size)
        assertEquals(staffId, result[0].userId)
        assertEquals("STAFF", result[0].role)
    }

    @Test
    fun `remove an active assignment revokes the grant`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        val grant = activeGrantFor(staffId)
        every {
            jdbc.query(
                match { it.contains("id, user_id FROM tenant_common.client_file_grants") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, UUID>>>()
            )
        } returns listOf(Pair(grant.id, grant.userId))
        every { grantRepo.findById(any()) } returns Optional.of(grant)

        service.unassign(clientId, staffId, "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")

        verify(exactly = 1) { grantRepo.save(match { it.revokedAt != null }) }
        verify { audit.record(eq(AuditRecorder.Actions.CLIENT_UNASSIGNED), eq("client"), any(), eq("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee"), any(), eq(clientId)) }
    }

    @Test
    fun `verify revoked access after unassignment`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF"))
        stubDedicatedFile()
        stubGrantCreateBoundary()
        val grant = activeGrantFor(staffId)
        every {
            jdbc.query(
                match { it.contains("id, user_id FROM tenant_common.client_file_grants") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, UUID>>>()
            )
        } returns listOf(Pair(grant.id, grant.userId))
        every { grantRepo.findById(any()) } returns Optional.of(grant)

        service.unassign(clientId, staffId, "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee")

        // Post-revocation: the grant is soft-deleted (revokedAt set), so the
        // firm-scoped active-grant lookup returns nothing and the object-level
        // access check for the staff user must now deny — even though the
        // user account itself is still ACTIVE.
        every {
            jdbc.query(
                match { it.contains("SELECT status FROM tenant_common.users") },
                any<Map<String, Any>>(),
                any<RowMapper<String>>()
            )
        } returns listOf("ACTIVE")
        every {
            grantRepo.findByUserIdAndTenantIdAndFirmIdAndRevokedAtIsNull(any(), tenantId, firmId)
        } returns emptyList()
        every { memberRepo.findByUserIdAndTenantIdAndFirmId(any(), tenantId, firmId) } returns emptyList()

        val canStillRead = grantService.hasAccess(staffId, clientFileId, "read")
        assertEquals(false, canStillRead)
    }

    @Test
    fun `removing a non-assigned user throws 404`() {
        withContext()
        stubUserRows(listOf(staffId to "STAFF"))
        stubDedicatedFile()
        every {
            jdbc.query(
                match { it.contains("id, user_id FROM tenant_common.client_file_grants") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, UUID>>>()
            )
        } returns emptyList()

        val ex = runCatching { service.unassign(clientId, staffId, "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is NoSuchElementException)
        assertTrue(ex.message!!.contains("not assigned"))
    }

    @Test
    fun `cross-firm user removal is rejected`() {
        withContext()
        stubUserRows(emptyList())
        stubDedicatedFile()

        val ex = runCatching { service.unassign(clientId, partnerId, "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee") }.exceptionOrNull()
        assertTrue(ex is NoSuchElementException)
        assertTrue(ex.message!!.contains("User not found"))
    }

    // ── my-clients ──────────────────────────────────────────────────────────

    @Test
    fun `my clients includes archived clients when their file grant is still active`() {
        withContext()
        val assignedClient = "99999999-9999-9999-9999-999999999999"

        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.client_file_grants cfg") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns listOf(UUID.fromString(assignedClient) to "direct")

        every {
            jdbc.query(
                match { it.contains("FROM tenant_common.work_group_members wgm") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns emptyList()

        every {
            jdbc.query(
                match { it.contains("c.id = ANY") && !it.contains("c.status <> 'ARCHIVED'") },
                any<Map<String, Any>>(),
                any<RowMapper<com.haawks.core.dto.AssignedClientResponse>>()
            )
        } returns listOf(
            com.haawks.core.dto.AssignedClientResponse(
                clientId = assignedClient,
                name = "Archived but accessible Co",
                status = "ARCHIVED",
                permission = "direct"
            )
        )

        val result = service.myClients(staffId)

        assertEquals(1, result.size)
        assertEquals(assignedClient, result[0].clientId)
        assertEquals("ARCHIVED", result[0].status)
        assertEquals("direct", result[0].permission)
    }

    @Test
    fun `my clients with no assignments is empty`() {
        withContext()
        every {
            jdbc.query(
                match { it.contains("SELECT DISTINCT cf.client_id") },
                any<Map<String, Any>>(),
                any<RowMapper<Pair<UUID, String>>>()
            )
        } returns emptyList()

        val result = service.myClients(staffId)
        assertTrue(result.isEmpty())
    }
}
