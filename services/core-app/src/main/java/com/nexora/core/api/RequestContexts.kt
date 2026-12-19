package com.nexora.core.api

import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * Request-scoped accessors for the trusted principal attributes that
 * [com.nexora.core.api.middleware.AuthInterceptor] publishes from the
 * verified JWT (X-User-ID, X-Role-Permissions, ...).
 *
 * Spring 7 removed the single-arg `RequestAttributes.getAttribute(name)`
 * overload, so go straight to the servlet attribute instead.
 */
object RequestContexts {

    /** The calling user, null when no authenticated principal is present. */
    fun actingUserId(): String? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.request?.getAttribute("X-User-ID") as? String

    /** The caller's effective permissions JSON (as published on the JWT). */
    fun callerPermissions(): String =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)
            ?.request?.getAttribute("X-Role-Permissions") as? String ?: "[]"
}
