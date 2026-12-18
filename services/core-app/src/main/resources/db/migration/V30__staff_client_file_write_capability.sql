-- V30: Sprint 3 — STAFF gains the client_file:write CAPABILITY.
--
-- The staff document-management workflow (My Clients → Client Details →
-- Client Files → Folders → Documents: upload / preview / download /
-- rename / move / copy) runs every write op under TWO tiers:
--
--   1. Role tier — the controller's @RequirePermission("client_file:write")
--      (RBACInterceptor). Before this migration the STAFF role carried no
--      write capability, so a staff member's object-level WRITE grant on a
--      client file (the Phase-6 "assignment") was dead weight: the request
--      403'd at the role tier before the grant was ever consulted.
--
--   2. Object tier — ClientFileGrantService.hasAccess /
--      ClientFileService.enforceObjectGrant still decides WHICH files the
--      caller may touch. A staff `read` grant stays read/preview/download
--      on that file; a `write` grant unlocks the full document ops on that
--      file only. FIRM_ADMIN ("*") is unchanged.
--
-- This only adds the write capability to the STAFF system role (mirroring
-- TeamService.standardRoleCatalog, which seeds the same set for new
-- firms). STAFF still holds NO clients:read / clients:write /
-- clients:manage / user:manage — staff see the firm's client catalog
-- never, and reach clients only through their own grants (/my-clients).
-- Custom (non-system) roles and every other role are untouched.
--
-- Idempotent set-union, convergent like V9/V23: re-runs are no-ops.

DO $$
DECLARE
    r RECORD;
BEGIN
    FOR r IN
        SELECT firm_id, name
        FROM tenant_common.roles
        WHERE is_system = TRUE
          AND name = 'STAFF'
    LOOP
        UPDATE tenant_common.roles
        SET permissions = (
            SELECT COALESCE(jsonb_agg(DISTINCT perm), '[]'::jsonb)
            FROM (
                SELECT jsonb_array_elements_text(permissions::jsonb) AS perm
                FROM (SELECT permissions FROM tenant_common.roles
                      WHERE firm_id = r.firm_id AND name = 'STAFF') AS cur
                UNION
                SELECT 'client_file:write' AS perm
            ) AS merged
        )
        WHERE firm_id = r.firm_id AND name = 'STAFF' AND is_system = TRUE;
    END LOOP;
END
$$;
