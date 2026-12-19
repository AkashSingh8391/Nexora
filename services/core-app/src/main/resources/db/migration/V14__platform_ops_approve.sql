-- =============================================================================
-- V14: Platform-operations approval write path (the "Approve" action in the
-- SYSTEM_ADMIN verification queue).
--
-- Approving a firm's PENDING users is a CROSS-TENANT write: the platform
-- role's session GUC scopes RLS to the "Haawks Platform" tenant, so it can
-- never touch another firm's user rows directly. This SECURITY DEFINER
-- function is the sanctioned write path, mirroring the V12/V13 read-model
-- views:
--
--   * SECURITY DEFINER + owned by the migration role (the RLS-exempt role V9
--     documents: BYPASSRLS in production, the superuser in local dev). The
--     runtime role only ever EXECUTEs the function — it gains NO DML on
--     tenant_common.users.
--   * A narrow contract, by design: it may only move PENDING → ACTIVE on the
--     named firm and only while the rows are live (deleted_at IS NULL). No
--     other status change, no tenant, no file/email/chat content — this is
--     the ONE write a platform admin can make, and it is sealed into the
--     audit chain by core-app (PlatformService.approveFirm), not here.
--   * Returns the number of rows actually activated, so a re-approve on an
--     already-ACTIVE firm returns 0, never an error.
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.platform_ops_approve_users(firm_id uuid)
RETURNS integer
LANGUAGE sql
SECURITY DEFINER
AS $$
    -- Single-statement SQL body: the UPDATE lives in a data-modifying CTE
    -- and the result is the number of rows actually activated.
    WITH approved AS (
        UPDATE tenant_common.users u
           SET status         = 'ACTIVE',
               email_verified = TRUE,
               updated_at     = NOW()
         WHERE u.firm_id = platform_ops_approve_users.firm_id
           AND u.status = 'PENDING'
           AND u.deleted_at IS NULL
        RETURNING 1
    )
    SELECT count(*) FROM approved;
$$;

-- Runtime role executes the function only.
DO $$
BEGIN
    BEGIN
        GRANT EXECUTE ON FUNCTION tenant_common.platform_ops_approve_users(uuid)
              TO nexora_app, nexora_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
END $$;
