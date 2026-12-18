package com.haawks.identity.service

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.DecodedJWT
import com.haawks.identity.config.IdentityProperties
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.temporal.ChronoUnit

@Service
class JwtService(private val props: IdentityProperties) {
    private val algorithm: Algorithm = Algorithm.HMAC256(props.jwtSecret)

    fun issueToken(
        userId: String,
        tenantId: String,
        firmId: String,
        roleId: String,
        roleName: String,
        permissions: String,
        userStatus: String,
        extraClaims: Map<String, Any> = emptyMap(),
        ttlSeconds: Long = 86_400
    ): String {
        val now = Instant.now()
        val builder = JWT.create()
            .withSubject(userId)
            .withClaim("tid", tenantId)
            .withClaim("fid", firmId)
            .withClaim("rid", roleId)
            .withClaim("role_name", roleName)
            .withClaim("perms", permissions)
            .withClaim("status", userStatus)
            .withIssuer(props.issuer)
            .withIssuedAt(now)

        for ((key, value) in extraClaims) {
            when (value) {
                is String -> builder.withClaim(key, value)
                is Int -> builder.withClaim(key, value)
                is Long -> builder.withClaim(key, value)
                is Boolean -> builder.withClaim(key, value)
            }
        }

        return builder.withExpiresAt(now.plusSeconds(ttlSeconds)).sign(algorithm)
    }

    fun parse(token: String): DecodedJWT? {
        return try {
            JWT.require(algorithm).withIssuer(props.issuer).build().verify(token)
        } catch (e: Exception) { null }
    }

    fun validate(token: String): DecodedJWT? {
        return try {
            JWT.require(algorithm)
                .withIssuer(props.issuer)
                .build()
                .verify(token)
        } catch (e: Exception) {
            null
        }
    }
}
