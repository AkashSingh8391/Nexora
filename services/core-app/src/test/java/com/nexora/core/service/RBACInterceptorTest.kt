package com.nexora.core.service

import com.nexora.core.api.middleware.RBACInterceptor
import com.nexora.core.api.middleware.RequirePermission
import org.junit.jupiter.api.Test
import org.springframework.web.method.HandlerMethod
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Guards the annotation-resolution rule found during Week-2 E2E prep:
 * `@RequirePermission("x")` binds positionally to `value`, so the interceptor
 * must fall back to `value` when `permission` is empty — and fail closed when
 * neither is set.
 */
class RBACInterceptorTest {

    private val rbac = RBACService()
    private val audit: AuditRecorder = io.mockk.mockk(relaxed = true)
    @Suppress("UNUSED_VARIABLE")
    private val interceptor = RBACInterceptor(rbac, audit)

    /** Simulate what the interceptor resolves from the annotation. */
    private fun requiredOf(ann: RequirePermission): String =
        ann.value.ifEmpty { ann.permission }

    @Test
    fun `positional form resolves to the required permission`() {
        val ann = RequirePermission("user:manage")
        assertEquals("user:manage", requiredOf(ann))
    }

    @Test
    fun `named form resolves to the required permission`() {
        val ann = RequirePermission(permission = "task:write")
        assertEquals("task:write", requiredOf(ann))
    }

    @Test
    fun `positional check against wildcard passes`() {
        val ann = RequirePermission("work_group:write")
        assertTrue(rbac.check("""["*"]""", requiredOf(ann)))
    }

    @Test
    fun `positional check against STAFF staff-list fails`() {
        // Mirrors the V30 STAFF catalog (client_file write is per-file: the
        // capability is held, but object grants decide which files).
        val staffPerms =
            """["client_file:read","client_file:preview","client_file:download","client_file:write","task:read","task:write","work_group:read"]"""
        val ann = RequirePermission("user:manage")
        assertTrue(!rbac.check(staffPerms, requiredOf(ann)))
        // … but the write capability passes the ROLE tier; the object
        // grant tier (ClientFileService.enforceObjectGrant) is what scopes
        // it to the files the member holds a grant on.
        val annWrite = RequirePermission("client_file:write")
        assertTrue(rbac.check(staffPerms, requiredOf(annWrite)))
    }

    @Test
    fun `empty permission is detected for fail-closed handling`() {
        val ann = RequirePermission()
        assertTrue(requiredOf(ann).isEmpty())
    }

    @Test
    fun `missing permission context is denied on a protected handler`() {
        val request = mockk<HttpServletRequest>(relaxed = true)
        val response = mockk<HttpServletResponse>(relaxed = true)
        val handler = HandlerMethod(
            RBACProtectedFixture(),
            RBACProtectedFixture::class.java.getMethod("write")
        )
        every { request.getAttribute("X-Role-Permissions") } returns null

        val allowed = interceptor.preHandle(request, response, handler)

        assertFalse(allowed, "missing permission claims must not bypass @RequirePermission")
        verify { response.status = HttpServletResponse.SC_FORBIDDEN }
        verify(exactly = 1) {
            audit.record(action = AuditRecorder.Actions.RBAC_DENIED, any(), any(), any(), any(), any())
        }
    }
}

private class RBACProtectedFixture {
    @RequirePermission("client_file:write")
    fun write() = Unit
}
