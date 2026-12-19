package com.nexora.core.api.middleware

import com.nexora.core.service.AuditRecorder
import com.nexora.core.service.RBACService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor

@Component
class RBACInterceptor(
    private val rbacService: RBACService,
    private val audit: AuditRecorder
) : HandlerInterceptor {

    private val log = LoggerFactory.getLogger(RBACInterceptor::class.java)

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        if (handler !is HandlerMethod) return true

        val requirePerm = handler.getMethodAnnotation(RequirePermission::class.java)
            ?: handler.beanType.getAnnotation(RequirePermission::class.java)
            ?: return true

        // AuthInterceptor normally supplies this ("[]" when the JWT omits
        // permissions). Keep this interceptor fail-closed as well, so a
        // missing attribute or a future registration/order change cannot
        // bypass a controller's @RequirePermission gate.
        val permissions = request.getAttribute("X-Role-Permissions") as? String ?: "[]"
        val userId = request.getAttribute("X-User-ID") as? String
        val tenantId = request.getAttribute("X-Tenant-ID") as? String

        // Kotlin binds `@RequirePermission("x")` positionally to `value`, leaving
        // `permission` empty — AliasFor only applies through Spring's annotation
        // introspection, not the direct accessor call. Resolve both forms.
        val required = requirePerm.value.ifEmpty { requirePerm.permission }

        if (required.isEmpty()) {
            // Annotation present but no permission resolvable — fail closed.
            log.warn("RBAC MISCONFIG: @RequirePermission without a permission on {}", request.requestURI)
            response.status = HttpServletResponse.SC_FORBIDDEN
            response.contentType = "application/json"
            response.writer.write("""{"error":"FORBIDDEN","message":"RBAC misconfiguration: missing permission"}""")
            return false
        }

        if (rbacService.check(permissions, required)) {
            return true
        }

        log.warn(
            "RBAC DENIED: tenant={} user={} permission={} path={}",
            tenantId, userId, required, request.requestURI
        )

        // Required security/audit event: every authorization denial is sealed
        // into the tenant's tamper-evident chain (skips silently if there's
        // no tenant context yet, e.g. the 400 no-tenant case handled upstream).
        audit.record(
            action = AuditRecorder.Actions.RBAC_DENIED,
            resourceType = "permission",
            details = mapOf(
                "required" to required,
                "granted" to permissions,
                "path" to request.requestURI,
                "method" to request.method
            ),
            actorUserId = userId,
            actorType = "USER",
            resourceId = null
        )

        response.status = HttpServletResponse.SC_FORBIDDEN
        response.contentType = "application/json"
        response.writer.write("""{"error":"FORBIDDEN","message":"Missing permission: $required"}""")
        response.writer.flush()
        return false
    }
}
