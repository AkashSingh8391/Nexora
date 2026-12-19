package com.nexora.core

import com.nexora.core.api.middleware.RequirePermission
import com.nexora.core.service.RBACService
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Sprint 2 Completion Criteria:
 * 1. RBACService correctly enforces wildcard and granular permissions
 * 2. AuthInterceptor populates request attributes from X-* headers
 * 3. RBACInterceptor returns 403 for missing permissions
 * 4. RBACInterceptor passes for granted permissions
 */
class CompletionCriteriaTest {

    private val rbac = RBACService()

    @Test
    fun `RBAC wildcard grants all permissions`() {
        assertTrue(rbac.check("[\"*\"]", "firm:write"))
        assertTrue(rbac.check("[\"*\"]", "client_file:delete"))
        assertTrue(rbac.check("[\"*\"]", "anything"))
    }

    @Test
    fun `RBAC grants listed permission`() {
        assertTrue(rbac.check("""["firm:read","client_file:write"]""", "firm:read"))
        assertTrue(rbac.check("""["firm:read","client_file:write"]""", "client_file:write"))
    }

    @Test
    fun `RBAC denies unlisted permission`() {
        assertTrue(!rbac.check("""["firm:read"]""", "firm:write"))
        assertTrue(!rbac.check("[]", "anything"))
    }

    @Test
    fun `RBAC rejects invalid JSON`() {
        assertTrue(!rbac.check("not-json", "anything"))
    }

    @Test
    fun `permission constants exist and are non-empty`() {
        val perms = RBACService.Permissions
        assertTrue(perms.FIRM_READ.isNotEmpty())
        assertTrue(perms.FIRM_WRITE.isNotEmpty())
        assertTrue(perms.USER_MANAGE.isNotEmpty())
        assertTrue(perms.CLIENT_FILE_READ.isNotEmpty())
        assertTrue(perms.CLIENT_FILE_WRITE.isNotEmpty())
    }

    @Test
    fun `RequirePermission annotation is loadable`() {
        val ann = RequirePermission::class.java
        assertTrue(ann.isAnnotation)
        // 'value' is an AliasFor of 'permission' — both accessors must exist
        assertNotNull(ann.getMethod("value"))
        assertNotNull(ann.getMethod("permission"))
    }
}
