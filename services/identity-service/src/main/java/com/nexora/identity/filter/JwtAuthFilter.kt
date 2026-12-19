package com.nexora.identity.filter

import com.nexora.identity.service.JwtService
import com.nexora.shared.tenant.TenantContext
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
class JwtAuthFilter(private val jwtService: JwtService) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain
    ) {
        // Establish the tenant context ONLY from a verified JWT. The acting
        // tenant keys the RLS session GUC, so it must come from claims the
        // service itself minted and re-verified — never from client headers.
        // Pre-tenant requests (login / register / refresh) carry no Bearer
        // token here and run with an EMPTY tenant GUC: their repository
        // access goes through the app-bound auth_* hint exceptions in V9,
        // and every un-tied write fails closed.
        try {
            val authHeader = request.getHeader(HttpHeaders.AUTHORIZATION)

            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                val token = authHeader.substring(7)
                val claims = jwtService.validate(token)
                if (claims != null) {
                    val userId = claims.subject
                    val tenantId = claims.getClaim("tid").asString()
                    val firmId = claims.getClaim("fid").asString()
                    val role = claims.getClaim("rid").asString() ?: "READ_ONLY"
                    val roleName = claims.getClaim("role_name").asString()
                    val permissions = claims.getClaim("perms").asString()

                    if (userId != null && SecurityContextHolder.getContext().authentication == null) {
                        val roleLabel = roleName ?: role
                        val authorities = listOf(SimpleGrantedAuthority("ROLE_$roleLabel"))
                        val auth = UsernamePasswordAuthenticationToken(userId, null, authorities)
                        auth.details = WebAuthenticationDetailsSource().buildDetails(request)

                        request.setAttribute("X-Tenant-ID", tenantId)
                        request.setAttribute("X-Firm-ID", firmId)
                        request.setAttribute("X-User-ID", userId)
                        request.setAttribute("X-Role", role)
                        request.setAttribute("X-Role-Name", roleName)
                        request.setAttribute("X-Role-Permissions", permissions)

                        SecurityContextHolder.getContext().authentication = auth

                        // Bind the acting tenant into the RLS session GUC for
                        // the DB work this (tenant-bound) request performs.
                        TenantContext.set(tenantId, firmId)
                    }
                }
            }

            filterChain.doFilter(request, response)
        } finally {
            // No tenant context may leak to the next request on this pooled
            // servlet thread — a stale GUC would silently re-scope the next
            // request's connection acquisition.
            TenantContext.clear()
        }
    }
}
