package com.haawks.core.service

import com.haawks.core.dto.AcceptInvitationRequest
import com.haawks.core.dto.AcceptInvitationResponse
import com.haawks.core.dto.ValidateInvitationRequest
import com.haawks.core.dto.ValidateInvitationResponse
import com.haawks.shared.tenant.TenantContext
import org.mindrot.jbcrypt.BCrypt
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.*

@Service
class InvitationService(
    private val jdbc: NamedParameterJdbcTemplate,
    private val audit: AuditRecorder
) {

    private val secureRandom = SecureRandom()
    private val tokenBytes = 32

    private val tokenTtlHours: Long = System.getenv("INVITATION_TOKEN_TTL_HOURS")?.toLongOrNull() ?: 168L

    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_ACCEPTED = "ACCEPTED"
        const val STATUS_EXPIRED = "EXPIRED"
        const val STATUS_REVOKED = "REVOKED"
    }

    fun generateRawToken(): String {
        val bytes = ByteArray(tokenBytes)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun hashToken(rawToken: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(rawToken.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    // ── CREATE ─────────────────────────────────────────────────────────────

    @Transactional
    fun createTokenForUser(userId: UUID): TokenResult {
        val tenant = TenantContext.tenantId() ?: throw IllegalStateException("Missing tenant context")
        val rawToken = generateRawToken()
        val tokenHash = hashToken(rawToken)
        val expiresAt = Instant.now().plusSeconds(tokenTtlHours * 3600)

        jdbc.update(
            """
            INSERT INTO tenant_common.invitation_tokens
              (id, tenant_id, user_id, token_hash, status, expires_at)
            VALUES (gen_random_uuid(), :tenantId, :userId, :tokenHash, 'PENDING', :expiresAt)
            """.trimIndent(),
            mapOf(
                "tenantId" to UUID.fromString(tenant),
                "userId" to userId,
                "tokenHash" to tokenHash,
                "expiresAt" to Date.from(expiresAt)
            )
        )

        audit.record(
            action = AuditRecorder.Actions.INVITATION_TOKEN_CREATED,
            resourceType = "invitation_token",
            details = mapOf("user_id" to userId.toString(), "expires_hours" to tokenTtlHours),
            actorUserId = null,
            resourceId = userId.toString()
        )

        return TokenResult(rawToken, expiresAt)
    }

    // ── VALIDATE (public, no JWT) ──────────────────────────────────────────

    fun validateToken(rawToken: String): ValidateInvitationResponse {
        val tokenHash = hashToken(rawToken)

        val rows = jdbc.query(
            """
            SELECT it.tenant_id, it.status, it.expires_at, it.accepted_at,
                   u.id AS user_id,
                   u.email, u.first_name, u.last_name, u.status AS user_status,
                   u.must_change_password,
                   f.name AS firm_name, r.name AS role_name
            FROM tenant_common.invitation_tokens it
            JOIN tenant_common.users u ON u.id = it.user_id
            LEFT JOIN tenant_common.firms f ON f.id = u.firm_id
            LEFT JOIN tenant_common.roles r ON r.id = u.role_id
            WHERE it.token_hash = :hash
            """.trimIndent(),
            mapOf("hash" to tokenHash)
        ) { rs, _ ->
            mapOf(
                "tenant_id" to rs.getObject("tenant_id", UUID::class.java).toString(),
                "status" to rs.getString("status"),
                "expires_at" to rs.getTimestamp("expires_at")?.toInstant(),
                "accepted_at" to rs.getTimestamp("accepted_at"),
                "user_id" to rs.getObject("user_id", UUID::class.java).toString(),
                "email" to rs.getString("email"),
                "first_name" to rs.getString("first_name"),
                "last_name" to rs.getString("last_name"),
                "user_status" to rs.getString("user_status"),
                "must_change_password" to rs.getBoolean("must_change_password"),
                "firm_name" to rs.getString("firm_name"),
                "role_name" to rs.getString("role_name")
            )
        }

        val row = rows.firstOrNull()
            ?: return ValidateInvitationResponse(
                valid = false,
                email = null,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "Invalid invitation link. Please check the URL or contact your Firm Admin."
            )

        // Bind the token's tenant so RLS policies apply.
        val tokenTenantId = row["tenant_id"] as String
        com.haawks.shared.tenant.TenantContext.set(tokenTenantId, null)

        val status = row["status"] as String
        val expiresAt = row["expires_at"] as Instant?
        val userStatus = row["user_status"] as String
        val email = row["email"] as String
        val userId = (row["user_id"] as String?) ?: ""
        val mustChangePassword = row["must_change_password"] as Boolean? ?: false

        if (status == STATUS_PENDING && expiresAt != null && Instant.now().isAfter(expiresAt)) {
            jdbc.update(
                "UPDATE tenant_common.invitation_tokens SET status = 'EXPIRED' WHERE token_hash = :hash",
                mapOf("hash" to tokenHash)
            )
            audit.record(
                action = AuditRecorder.Actions.INVITATION_TOKEN_EXPIRED,
                resourceType = "invitation_token",
                details = mapOf("user_status" to userStatus),
                actorUserId = null,
                resourceId = email
            )
            return ValidateInvitationResponse(
                valid = false,
                email = email,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "Invitation link has expired. Please contact your Firm Admin for a new invitation."
            )
        }

        if (status == STATUS_ACCEPTED) {
            return ValidateInvitationResponse(
                valid = false,
                email = email,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "This invitation has already been used. You can sign in with your credentials."
            )
        }

        if (status == STATUS_REVOKED) {
            return ValidateInvitationResponse(
                valid = false,
                email = email,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "This invitation has been revoked. Please contact your Firm Admin."
            )
        }

        return when {
            // Fully onboarded — reject, they should sign in normally.
            userStatus == "ACTIVE" && !mustChangePassword -> ValidateInvitationResponse(
                valid = false,
                email = email,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "This account is already active. Please sign in."
            )
            // ACTIVE but onboarding incomplete (mustChangePassword): allow
            // the member to set their password via the invitation link.
            userStatus == "ACTIVE" && mustChangePassword -> ValidateInvitationResponse(
                valid = true,
                email = email,
                firmName = (row["firm_name"] as String?) ?: "your firm",
                roleName = (row["role_name"] as String?) ?: "Staff",
                staffName = row["first_name"] as String?,
                expiresAt = expiresAt?.toString(),
                message = null
            )
            userStatus == "REJECTED" -> ValidateInvitationResponse(
                valid = false,
                email = email,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "This invitation was rejected by your Firm Admin."
            )
            userStatus == "SUSPENDED" -> ValidateInvitationResponse(
                valid = false,
                email = email,
                firmName = null,
                roleName = null,
                staffName = null,
                expiresAt = null,
                message = "This account has been suspended."
            )
            else -> ValidateInvitationResponse(
                valid = true,
                email = email,
                firmName = (row["firm_name"] as String?) ?: "your firm",
                roleName = (row["role_name"] as String?) ?: "Staff",
                staffName = row["first_name"] as String?,
                expiresAt = expiresAt?.toString(),
                message = null
            )
        }
    }

    // ── ACCEPT (public, no JWT) ────────────────────────────────────────────

    @Transactional
    fun acceptInvitation(rawToken: String, password: String, firstName: String?, lastName: String?): AcceptInvitationResponse {
        val tokenHash = hashToken(rawToken)

        val tokenRow = jdbc.query(
            """
            SELECT it.tenant_id, it.id, it.status, it.expires_at, it.user_id,
                   u.email, u.first_name, u.last_name, u.status AS user_status,
                   u.must_change_password,
                   f.name AS firm_name
            FROM tenant_common.invitation_tokens it
            JOIN tenant_common.users u ON u.id = it.user_id
            LEFT JOIN tenant_common.firms f ON f.id = u.firm_id
            WHERE it.token_hash = :hash
            """.trimIndent(),
            mapOf("hash" to tokenHash)
        ) { rs, _ ->
            mapOf(
                "tenant_id" to rs.getObject("tenant_id", UUID::class.java).toString(),
                "id" to rs.getObject("id", UUID::class.java).toString(),
                "status" to rs.getString("status"),
                "expires_at" to rs.getTimestamp("expires_at")?.toInstant(),
                "user_id" to rs.getObject("user_id", UUID::class.java).toString(),
                "email" to rs.getString("email"),
                "first_name" to rs.getString("first_name"),
                "last_name" to rs.getString("last_name"),
                "user_status" to rs.getString("user_status"),
                "must_change_password" to rs.getBoolean("must_change_password"),
                "firm_name" to rs.getString("firm_name")
            )
        }.firstOrNull()
            ?: return AcceptInvitationResponse(false, "Invalid invitation link.")

        // Bind tenant context from the token for RLS.
        val tokenTenantId = tokenRow["tenant_id"] as String
        com.haawks.shared.tenant.TenantContext.set(tokenTenantId, null)

        val status = tokenRow["status"] as String
        val userStatus = tokenRow["user_status"] as String
        val mustChangePassword = tokenRow["must_change_password"] as Boolean? ?: false
        val expiresAt = tokenRow["expires_at"] as Instant?
        val userId = tokenRow["user_id"] as String

        if (status != STATUS_PENDING) {
            return AcceptInvitationResponse(false, "This invitation has already been used or revoked.")
        }
        if (expiresAt != null && Instant.now().isAfter(expiresAt)) {
            jdbc.update(
                "UPDATE tenant_common.invitation_tokens SET status = 'EXPIRED' WHERE token_hash = :hash",
                mapOf("hash" to tokenHash)
            )
            return AcceptInvitationResponse(false, "Invitation link has expired. Please contact your Firm Admin.")
        }
        if (userStatus != "PENDING_APPROVAL" && !(userStatus == "ACTIVE" && mustChangePassword)) {
            return AcceptInvitationResponse(false, "This account is no longer awaiting acceptance.")
        }

        val passwordHash = BCrypt.hashpw(password, BCrypt.gensalt(10))

        if (userStatus == "PENDING_APPROVAL") {
            // First-time acceptance: set password, flip to ACCEPTED.
            jdbc.update(
                """
                UPDATE tenant_common.users
                SET password_hash = :passwordHash,
                    first_name = COALESCE(:firstName, first_name),
                    last_name  = COALESCE(:lastName, last_name),
                    status = 'ACCEPTED',
                    updated_at = NOW()
                WHERE id = :userId
                """.trimIndent(),
                mapOf(
                    "passwordHash" to passwordHash,
                    "firstName" to firstName,
                    "lastName" to lastName,
                    "userId" to UUID.fromString(userId)
                )
            )
        } else if (userStatus == "ACTIVE" && mustChangePassword) {
            // Onboarding completion: set permanent password, clear flag.
            jdbc.update(
                """
                UPDATE tenant_common.users
                SET password_hash = :passwordHash,
                    must_change_password = FALSE,
                    updated_at = NOW()
                WHERE id = :userId
                """.trimIndent(),
                mapOf(
                    "passwordHash" to passwordHash,
                    "userId" to UUID.fromString(userId)
                )
            )
        }

        jdbc.update(
            "UPDATE tenant_common.invitation_tokens SET status = 'ACCEPTED', accepted_at = NOW() WHERE id = :id",
            mapOf("id" to tokenRow["id"])
        )

        audit.record(
            action = AuditRecorder.Actions.INVITATION_ACCEPTED,
            resourceType = "user",
            details = mapOf(
                "email" to (tokenRow["email"] as String),
                "firm" to (tokenRow["firm_name"] as String?)
            ),
            actorUserId = userId,
            resourceId = userId
        )

        return AcceptInvitationResponse(
            success = true,
            message = "Account created. Please verify your email to activate your account.",
            email = tokenRow["email"] as String
        )
    }

    // ── Data classes ───────────────────────────────────────────────────────

    data class TokenResult(
        val rawToken: String,
        val expiresAt: Instant
    )
}
