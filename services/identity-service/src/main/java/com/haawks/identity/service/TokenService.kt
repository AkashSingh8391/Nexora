package com.haawks.identity.service

import com.haawks.identity.config.IdentityProperties
import com.haawks.identity.domain.Role
import com.haawks.identity.domain.Session
import com.haawks.identity.domain.User
import com.haawks.identity.repository.SessionRepository
import com.haawks.identity.service.JwtService
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.*

@Service
class TokenService(
    private val jwtService: JwtService,
    private val sessionRepository: SessionRepository,
    private val redis: StringRedisTemplate,
    private val props: IdentityProperties
) {
    fun issue(user: User, firmId: UUID, role: Role): TokenPair {
        val access = jwtService.issueToken(
            user.id.toString(),
            user.tenantId.toString(),
            firmId.toString(),
            role.id.toString(),
            role.name,
            role.permissions,
            user.status
        )
        val refresh = UUID.randomUUID().toString()

        val session = Session(
            userId = user.id,
            tokenHash = hash(refresh),
            expiresAt = Instant.now().plusSeconds(props.refreshTokenTtlSec)
        )
        sessionRepository.save(session)

        return TokenPair(
            accessToken = access,
            refreshToken = refresh,
            expiresIn = props.accessTokenTtlSec,
            user = UserInfo(
                id = user.id,
                email = user.email,
                firstName = user.firstName,
                lastName = user.lastName,
                roleId = role.id,
                roleName = role.name,
                permissions = role.permissions,
                status = user.status,
                firmId = firmId,
                tenantId = user.tenantId,
                autoLockMinutes = user.autoLockMinutes,
                mfaEnabled = user.mfaEnabled
            )
        )
    }

    /** Short-lived challenge token: the client must present it alongside the MFA code. */
    fun issueMfaChallenge(user: User, firmId: UUID, role: Role): TokenPair {
        val challenge = jwtService.issueToken(
            user.id.toString(),
            user.tenantId.toString(),
            firmId.toString(),
            role.id.toString(),
            role.name,
            role.permissions,
            user.status,
            extraClaims = mapOf("purpose" to "mfa_challenge"),
            ttlSeconds = 300
        )
        // No refresh token for a challenge — the client must complete MFA within 5 min.
        return TokenPair(
            accessToken = challenge,
            refreshToken = null,
            expiresIn = 300,
            user = UserInfo(
                id = user.id,
                email = user.email,
                firstName = user.firstName,
                lastName = user.lastName,
                roleId = role.id,
                roleName = role.name,
                permissions = role.permissions,
                status = user.status,
                firmId = firmId,
                tenantId = user.tenantId,
                mfaEnabled = user.mfaEnabled
            )
        )
    }

    /** Dev-only temp-password challenge: short-lived token requiring forced password change. */
    fun issueTempPasswordChallenge(user: User, firmId: UUID, role: Role): TokenPair {
        val challenge = jwtService.issueToken(
            user.id.toString(),
            user.tenantId.toString(),
            firmId.toString(),
            role.id.toString(),
            role.name,
            role.permissions,
            user.status,
            extraClaims = mapOf("purpose" to "temp_password_challenge"),
            ttlSeconds = 600
        )
        return TokenPair(
            accessToken = challenge,
            refreshToken = null,
            expiresIn = 600,
            user = UserInfo(
                id = user.id,
                email = user.email,
                firstName = user.firstName,
                lastName = user.lastName,
                roleId = role.id,
                roleName = role.name,
                permissions = role.permissions,
                status = user.status,
                firmId = firmId,
                tenantId = user.tenantId,
                mfaEnabled = user.mfaEnabled,
                mustChangePassword = true
            )
        )
    }

    fun validateAccess(token: String): DecodedClaims? {
        val claims = jwtService.validate(token) ?: return null
        return DecodedClaims(
            userId = claims.subject ?: return null,
            tenantId = claims.getClaim("tid").asString(),
            firmId = claims.getClaim("fid").asString(),
            roleId = claims.getClaim("rid").asString(),
            roleName = claims.getClaim("role_name").asString()
        )
    }

    fun revoke(refreshToken: String) {
        val hash = hash(refreshToken)
        val session = sessionRepository.findByTokenHash(hash)
        if (session != null) {
            val revoked = session.copy(revokedAt = Instant.now())
            sessionRepository.save(revoked)
            redis.opsForValue().set("revoked:$hash", "1", props.refreshTokenTtlSec, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private fun hash(raw: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
}

data class TokenPair(
    val accessToken: String,
    /** Null for MFA challenge pairs: the client must complete /mfa/verify before it gets a refresh token. */
    val refreshToken: String? = null,
    val expiresIn: Long,
    val user: UserInfo
)

data class UserInfo(
    val id: UUID,
    val email: String,
    val firstName: String?,
    val lastName: String?,
    val roleId: UUID,
    val roleName: String,
    val permissions: String,
    /** Account status: PENDING (verify email) | ACTIVE | SUSPENDED. Drives the shell banner. */
    val status: String,
    val firmId: UUID,
    val tenantId: UUID,
    /** §120 auto-lock timer (idle minutes, 0 = off) — the client enforces the lock locally. */
    val autoLockMinutes: Int = 0,
    /** MFA (Gap 2): when true the password /login returns a challenge pair instead of full tokens. */
    val mfaEnabled: Boolean = false,
    /** Dev-only temp-password onboarding: when true the client must redirect to /force-password-change. */
    val mustChangePassword: Boolean = false
)

data class DecodedClaims(
    val userId: String,
    val tenantId: String,
    val firmId: String,
    val roleId: String,
    val roleName: String?
)
