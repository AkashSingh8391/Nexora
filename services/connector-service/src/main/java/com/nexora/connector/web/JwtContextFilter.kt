package com.nexora.connector.web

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

/**
 * Verifies the Bearer JWT minted by identity-service (the same token the
 * frontend already uses against core-app / capture-service) and publishes
 * its claims as `jwt.tenant` / `jwt.firm` / `jwt.user` / `jwt.role`
 * request attributes.
 *
 * Mirrors capture-service's [com.nexora.capture.web.JwtContextFilter]
 * verbatim: one shared HMAC secret (IDENTITY_JWT_SECRET /
 * identity.jwt-secret, issuer nexora-identity) is what lets every service
 * verify identity's tokens.
 *
 * SECURITY POSTURE (fail-closed, no weakening):
 *  - the token is verified with the HMAC key + issuer; on ANY failure the
 *    `jwt.*` attributes are left unset and the downstream controller
 *    rejects the request (401).
 *  - the tenant/firm context comes ONLY from the verified token's claims
 *    (published to [com.nexora.shared.tenant.TenantContext] by the
 *    service layer, not here — a filter must not touch the tenant
 *    thread-locals it doesn't own). Client-controlled `X-Tenant-ID` /
 *    `X-Firm-ID` headers are NEVER read (the tenant-spoofing vector
 *    core-app explicitly blocks).
 *  - ConnectorStaffController enforces the admin role and capture approval.
 */
@Component
@Order(0)
class JwtContextFilter(
    @Value("\${identity.jwt-secret:change-me-in-production}") private val jwtSecret: String,
    @Value("\${identity.issuer:nexora-identity}") private val issuer: String
) : Filter {

    private val log = LoggerFactory.getLogger(javaClass)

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
            } catch (e: Exception) {
                // Invalid / expired / foreign-issuer token → jwt.* stays
                // unset; the controller rejects with 401 (no header
                // fallback).
                log.debug("connector-facade: JWT context not usable: ${e.message}")
            }
        }

        chain.doFilter(http, response)
    }
}
