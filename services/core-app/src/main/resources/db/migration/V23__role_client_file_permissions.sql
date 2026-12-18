-- V23: Security-audit ISSUE 3 — reconcile the seeded system roles with the
-- permission vocabulary the client-file endpoints actually enforce.
--
-- Root cause: V1's seed rows (and firms seeded by TeamService.ensureRoleCatalog
-- before its catalog was fixed) carry the legacy PRD words ("files:read",
-- "documents:read") that NO endpoint checks, while the controllers gate on
-- "client_file:read" / "client_file:preview" / "client_file:download" /
-- "client_file:write" / "clients:read" / "clients:write". Net effect: a
-- PARTNER/ACCOUNTANT/CLIENT/READ_ONLY user with a valid object grant still
-- 403'd on every client-file endpoint — capability and object layers agreed
-- on different words.
--
-- Fix: idempotently UNION the enforced vocabulary into each system role's
-- permission set (least-privilege per role, mirrors TeamService.CATALOG):
--   STAFF      + client_file:download
--   PARTNER    + client_file:{read,preview,download,write}
--   ACCOUNTANT + client_file:{read,preview,download,write}
--   CLIENT     + client_file:{read,preview,download}
--   READ_ONLY  + client_file:{read,preview,download}
-- Legacy strings are KEPT (PRD wording, no endpoint depends on their
-- absence); FIRM_ADMIN ("*") and custom (non-system) roles are untouched,
-- and nothing gains "clients:manage", "user:manage" or "*".
--
-- Re-runs are no-ops (set-union is idempotent), matching V9's convergent
-- style. Both services share this database; core-app owns the runtime
-- role catalog, so the migration lives here.

DO $$
DECLARE
    r RECORD;
    extra_perms TEXT[];
BEGIN
    -- (role_name, enforced permissions to guarantee present)
    FOR r IN
        SELECT firm_id, name, permissions::text AS perms
        FROM tenant_common.roles
        WHERE is_system = TRUE
          AND name IN ('STAFF', 'PARTNER', 'ACCOUNTANT', 'CLIENT', 'READ_ONLY')
    LOOP
        extra_perms := CASE r.name
            WHEN 'STAFF'      THEN ARRAY['client_file:download']
            WHEN 'PARTNER'    THEN ARRAY['client_file:read','client_file:preview','client_file:download','client_file:write']
            WHEN 'ACCOUNTANT' THEN ARRAY['client_file:read','client_file:preview','client_file:download','client_file:write']
            WHEN 'CLIENT'     THEN ARRAY['client_file:read','client_file:preview','client_file:download']
            ELSE ARRAY['client_file:read','client_file:preview','client_file:download']
        END;

        -- Idempotent set-union: keep every existing permission (legacy PRD
        -- words stay) and add the enforced vocabulary missing for this role.
        -- `UNION` de-duplicates, so a re-run converges to a no-op.
        UPDATE tenant_common.roles
        SET permissions = (
            SELECT COALESCE(jsonb_agg(DISTINCT perm), '[]'::jsonb)
            FROM (
                SELECT jsonb_array_elements_text(permissions::jsonb) AS perm
                FROM (SELECT permissions FROM tenant_common.roles
                      WHERE firm_id = r.firm_id AND name = r.name) AS cur
                UNION
                SELECT extra_perms[i] AS perm
                FROM generate_series(1, array_length(extra_perms, 1)) AS gs(i)
            ) AS merged
        )
        WHERE firm_id = r.firm_id AND name = r.name AND is_system = TRUE;
    END LOOP;
END
$$;
