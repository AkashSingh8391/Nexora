package com.haawks.core.filter

import com.haawks.shared.tenant.TenantContext
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component

/**
 * Establishes and clears the per-request tenant context for the servlet
 * thread that serves the request.
 *
 * The ONLY trusted source of the acting tenant is the Bearer JWT verified
 * by [JwtContextFilter] (order 0), which publishes its claims as the
 * `jwt.tenant` / `jwt.firm` request attributes. Client-controlled
 * `X-Tenant-ID` / `X-Firm-ID` request HEADERS are never read: they are
 * spoofable, and the tenant context is what keys the RLS session GUC, so
 * trusting them would let any client pick which tenant's rows they can
 * touch (tenant-header spoofing attack).
 *
 * Runs at order 1 (after [JwtContextFilter]); [AuthInterceptor] later
 * re-asserts the same verified values at handler level. The finally-block
 * clear guarantees no tenant context leaks to the next request on this
 * pooled servlet thread (which would otherwise silently re-scope the RLS
 * GUC of the next request's first connection acquisition).
 */
@Component
@Order(1)
class TenantHeaderFilter : Filter {
    override fun doFilter(
        request: ServletRequest,
        response: ServletResponse,
        chain: FilterChain
    ) {
        val http = request as HttpServletRequest
        val tenantId = http.getAttribute("jwt.tenant") as? String
        val firmId = http.getAttribute("jwt.firm") as? String

        if (tenantId != null) {
            TenantContext.set(tenantId, firmId)
        }

        try {
            chain.doFilter(request, response)
        } finally {
            TenantContext.clear()
        }
    }
}
