package com.nexora.core.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class RBACServiceTest {

    private val rbac = RBACService()

    @Test
    fun `returns true for wildcard`() {
        assertTrue(rbac.check("[\"*\"]", "anything:goes"))
    }

    @Test
    fun `returns true when permission is in list`() {
        assertTrue(rbac.check("""["firm:read","client_file:write"]""", "firm:read"))
    }

    @Test
    fun `returns false when permission is missing`() {
        assertFalse(rbac.check("""["firm:read"]""", "firm:write"))
    }

    @Test
    fun `returns false on invalid json`() {
        assertFalse(rbac.check("not-json", "firm:read"))
    }
}
