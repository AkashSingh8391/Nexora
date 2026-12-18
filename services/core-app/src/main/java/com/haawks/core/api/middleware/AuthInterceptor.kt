package com.haawks.core.api.middleware

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor
import java.util.*

@Component
class AuthInterceptor : HandlerInterceptor {

    private val log = LoggerFactory.getLogger(AuthInterceptor::class.java)

    // Public endpoint class names — no HandlerMethod import needed.
    private val publicClasses = setOf(
        "com.haawks.core.controller.InvitationController"
    )

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        // Defensive: unwrap Spring wrappers (HandlerMethod, CGLIB proxies).
        val handlerCls = when (handler) {
            is org.springframework.web.method.HandlerMethod -> handler.bean.javaClass
            else -> handler.javaClass
        }

        // Public endpoints: invitation validation/accept (no JWT required),
        // and the external share-link resolver (V26): a share link is
        // followed by an anonymous visitor — the link token (optionally
        // password) is the credential, so no tenant JWT is required and no
        // tenant context is bound (the V26 DEFINER functions are the only
        // untenanted read/write path to the RLS-scoped link tables).
        val isPublic = handlerCls.name.startsWith("com.haawks.core.controller.InvitationController")
            || request.requestURI.startsWith("/api/v1/invitation/")
            || request.requestURI.startsWith("/api/share/")

        if (isPublic) {
            log.debug("AuthInterceptor: allowing public endpoint {}", request.requestURI)
            return true
        }

        val tenant = (request.getAttribute("jwt.tenant") as? String) ?: run {
            response.status = HttpServletResponse.SC_UNAUTHORIZED
            response.writer.write("""{"error":"MISSING_AUTHENTICATED_TENANT","message":"A valid authenticated tenant is required"}""")
            return false
        }

        val firm = request.getAttribute("jwt.firm") as? String
        val user = request.getAttribute("jwt.user") as? String
        val role = request.getAttribute("jwt.role") as? String
        val permissions = request.getAttribute("jwt.permissions") as? String ?: "[]"

        request.setAttribute("X-Tenant-ID", tenant)
        request.setAttribute("X-Firm-ID", firm ?: "")
        request.setAttribute("X-User-ID", user ?: "")
        request.setAttribute("X-Role-ID", role ?: "")
        request.setAttribute("X-Role-Permissions", permissions)

        com.haawks.shared.tenant.TenantContext.set(tenant, firm)

        return true
    }
}
