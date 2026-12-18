-- V22: Phase 5 — Client File Integration.
-- Enforces "every client has exactly ONE dedicated client file" at the
-- schema level and repairs pre-Phase-3 clients that never got one.

-- 1. Race backstop for the dedicated-file invariant. The app does
--    check-then-insert for matter_ref='DEFAULT' files; a second concurrent
--    creator would otherwise slip through. Partial unique index keeps
--    multiple NON-default files per client (engagements) legal while
--    making a second DEFAULT file a constraint violation that the service
--    catches as a DuplicateKeyException and re-selects on.
CREATE UNIQUE INDEX IF NOT EXISTS idx_client_files_dedicated
    ON tenant_common.client_files (tenant_id, client_id, matter_ref)
    WHERE matter_ref = 'DEFAULT' AND deleted_at IS NULL;

-- 2. Backfill: any live client in `clients` (V21) without a live DEFAULT
--    client file gets one now. Idempotent — re-running matches nothing.
--    Naming mirrors the app's auto-create convention
--    ("Default File - <client name>").
INSERT INTO tenant_common.client_files
    (id, tenant_id, firm_id, client_id, matter_ref, name, description, status, tags, created_at, updated_at)
SELECT
    gen_random_uuid(),
    c.tenant_id, c.firm_id, c.id, 'DEFAULT',
    'Default File - ' || c.name,
    'Auto-created dedicated client file (V22 backfill)',
    COALESCE(c.status, 'ACTIVE'),
    '{}'::text[],
    NOW(), NOW()
FROM tenant_common.clients c
WHERE c.deleted_at IS NULL
  AND NOT EXISTS (
      SELECT 1 FROM tenant_common.client_files cf
      WHERE cf.client_id = c.id
        AND cf.tenant_id = c.tenant_id
        AND cf.firm_id = c.firm_id
        AND cf.matter_ref = 'DEFAULT'
        AND cf.deleted_at IS NULL
  );
