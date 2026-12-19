package com.nexora.core.service

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Security-audit ISSUE 3: the documented role→permission matrix.
 *
 * Pins the least-privilege invariants of [standardRoleCatalog] — the exact
 * set TeamService seeds into every firm — so a future edit that quietly
 * grants a non-admin role `*`, `clients:manage`, or `user:manage` fails a
 * test instead of shipping an over-privileged role.
 *
 * The matrix (mirrors V23's per-role additions, plus V30):
 *   FIRM_ADMIN  *  (wildcards every firm capability; RBACService keeps
 *               platform:* gated — `*` does NOT leak into the platform API)
 *   STAFF       client_file:{read,preview,download,write} + task +
 *               work_group:read (V30: write capability is per-client-file —
 *               the firm's object-level grant decides which of a staff
 *               member's assigned files may be written; NO clients:*,
 *               NO user:manage)
 *   PARTNER     files:*, client_file:{read,preview,download,write},
 *               clients:{read,write}, reports:read
 *   ACCOUNTANT  files:*, client_file:{read,preview,download,write},
 *               clients:read, reports:read
 *   CLIENT      files:read, documents:read, client_file:{read,preview,download}
 *   READ_ONLY   files:read, clients:read, client_file:{read,preview,download}
 */
class TeamServiceRoleMatrixTest {

    private val matrix = standardRoleCatalog

    @Test
    fun `only FIRM_ADMIN holds the wildcard`() {
        val withWildcard = matrix.filterValues { it.contains("*") }.keys
        assertEquals(setOf("FIRM_ADMIN"), withWildcard,
            "exactly one role may carry '*' — over-privileging a staff role is a critical finding")
    }

    @Test
    fun `no non-admin role may manage clients or users`() {
        val offLimits = setOf("clients:manage", "user:manage", "mfa:manage", "evidence:export", "audit:read")
        for ((role, perms) in matrix) {
            if (role == "FIRM_ADMIN") continue
            val leaked = perms.filter { it in offLimits }
            assertTrue(leaked.isEmpty(), "$role unexpectedly carries admin capabilities: $leaked")
        }
    }

    @Test
    fun `document-management roles carry client_file write and read-only roles never do`() {
        // V30: STAFF manages documents on the client files the firm grants
        // them (object-grant tier scopes WHICH files; the role tier just
        // unlocks the capability).
        for (role in setOf("STAFF", "PARTNER", "ACCOUNTANT")) {
            assertTrue(matrix[role]!!.contains("client_file:write"), "$role must be able to write files")
        }
        for (role in setOf("CLIENT", "READ_ONLY")) {
            assertTrue(!matrix[role]!!.contains("client_file:write"),
                "$role must NOT carry client_file:write (least privilege)")
        }
    }

    @Test
    fun `every non-admin role that touches clients carries the enforced read vocabulary`() {
        // The client-file endpoints gate on client_file:read — a role that is
        // shown client documents must at minimum hold that.
        for (role in setOf("STAFF", "PARTNER", "ACCOUNTANT", "CLIENT", "READ_ONLY")) {
            assertTrue(matrix[role]!!.contains("client_file:read"),
                "$role needs client_file:read to use the client-file endpoints at all")
        }
    }

    @Test
    fun `clients write is limited to the partner role`() {
        // FIRM_ADMIN covers it via the wildcard; of the named permissions,
        // only PARTNER lists clients:write explicitly.
        val explicit = matrix.filterValues { it.contains("clients:write") }.keys
        assertEquals(setOf("PARTNER"), explicit,
            "only PARTNER carries an explicit clients:write")
        // Nobody outside admin+partner may create/edit clients.
        for (role in setOf("STAFF", "ACCOUNTANT", "CLIENT", "READ_ONLY")) {
            assertTrue(matrix[role]!!.none { it == "clients:write" || it == "*" },
                "$role must not be able to create/edit clients")
        }
    }
}
