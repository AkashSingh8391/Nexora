package com.haawks.core.filter

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.io.IOException

/**
 * Verifies the Bearer JWT minted by identity-service and publishes its claims
 * as request attributes (`jwt.tenant`, `jwt.firm`, `jwt.user`, `jwt.role`,
 * `jwt.permissions`). Those verified claims are the ONLY tenant-context
 * source in core-app: `TenantHeaderFilter` and `AuthInterceptor` read the
 * `jwt.*` attributes and never fall back to client-controlled `X-*` headers
 * (the tenant claim keys the RLS session GUC, so a spoofable header would
 * let a client pick which tenant's rows it touches).
 *
 * An absent or invalid token leaves the `jwt.*` attributes unset and the
 * downstream interceptor rejects the request with 401
 * `MISSING_AUTHENTICATED_TENANT` — pre-authenticated traffic simply does
 * not reach the tenant-keyed endpoints.
 *
 * The secret/issuer defaults must match identity-service's IdentityProperties
 * (issuer "haawks-identity", secret "change-me-in-production"); both are
 * overridable via env (JWT_SECRET / JWT_ISSUER) for real deployments.
 */
@Component
@Order(0)
class JwtContextFilter(
    // Bind to the SAME secret source identity-service signs with (IDENTITY_JWT_SECRET,
    // relaxed-bound to the `identity.jwt-secret` property). A single shared secret is what
    // lets core-app verify identity's JWTs; in production this is one Vault-managed value.
    @Value("\${identity.jwt-secret:change-me-in-production}") private val jwtSecret: String,
    @Value("\${identity.issuer:haawks-identity}") private val issuer: String
) : Filter {

    private val log = LoggerFactory.getLogger(JwtContextFilter::class.java)

    override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
        val http = request as HttpServletRequest
        val header = http.getHeader("Authorization")

        if (header != null && header.startsWith("Bearer ")) {
            val token = header.removePrefix("Bearer ").trim()
            try {
                val claims = JWT
                    .require(Algorithm.HMAC256(jwtSecret))
                    .withIssuer(issuer)
                    .build()
                    .verify(token)
                http.setAttribute("jwt.tenant", claims.getClaim("tid").asString())
                http.setAttribute("jwt.firm", claims.getClaim("fid").asString())
                http.setAttribute("jwt.user", claims.subject)
                http.setAttribute("jwt.role", claims.getClaim("role_name").asString())
                // perms is a JSON-array STRING inside the token, e.g. ["*"]
                http.setAttribute("jwt.permissions", claims.getClaim("perms").asString())
            } catch (e: Exception) {
                // Invalid/expired/foreign token → leave jwt.* unset; the
                // interceptor then rejects the request (no header fallback).
                log.debug("JWT context not usable: ${e.message}")
            }
        }

        chain.doFilter(http, response)
    }
}
