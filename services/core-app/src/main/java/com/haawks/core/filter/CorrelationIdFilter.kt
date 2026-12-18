package com.haawks.core.filter

import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Per-request correlation id (§15.2 error states: "500 shows the correlation
 * ref"). Runs OUTSIDE the servlet chain (highest-order Filter, not an
 * interceptor) so it is still in the stack when the global error handler
 * writes a 500 — the error response carries the same id in the
 * `X-Correlation-Id` response header, and [com.haawks.core.exception.CoreExceptionHandler]
 * can read it from the request attribute to put it in the JSON body.
 *
 * If the client already sent an `X-Correlation-Id` it is honoured (the
 * caller's id flows through to logs/responses unchanged); otherwise one is
 * minted. This is an untrusted header — it is only ever propagated, never
 * used for authorization.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationIdFilter : Filter {

    companion object {
        const val HEADER = "X-Correlation-Id"
        const val REQUEST_ATTR = "correlation.id"
    }

    override fun doFilter(req: ServletRequest, res: ServletResponse, chain: FilterChain) {
        val httpReq = req as HttpServletRequest
        val httpRes = res as HttpServletResponse
        val id = httpReq.getHeader(HEADER)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        httpReq.setAttribute(REQUEST_ATTR, id)
        httpRes.setHeader(HEADER, id)
        chain.doFilter(req, res)
    }
}
