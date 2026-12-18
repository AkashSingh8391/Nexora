-- V32 — Phase 1: General Inbox Tray upload (MVP PRD §6.7 Mode A).
--
-- Firm-level (client-less) intake: a document uploaded into the general
-- inbox tray carries NO client / client-file pre-assignment — the capture
-- pipeline (OCR / metadata / classification / client matching) decides the
-- filing destination later. This migration makes that representable:
--
--   1. files.client_file_id → nullable.
--      A general-inbox document row is (tenant_id, firm_id, NULL, NULL) —
--      firm storage, no client. The RLS tenant policy is widened to admit
--      the NULL-client-file rows (§3 below); existing rows keep their
--      value, and every non-NULL row still satisfies the original
--      client-file EXISTS clause exactly as before (the widening only
--      adds the `client_file_id IS NULL` branch — it removes no existing
--      visibility check).
--
--   2. document_captures.client_file_id → nullable.
--      Inbox captures register with a NULL client file; the denormalised
--      client_id is already nullable (V31) and stays NULL for inbox rows.
--      `upload_source` gains the value 'inbox' (column is free-form
--      VARCHAR(50), V31 default 'client_file_upload') — no CHECK to add.
--
--   3. files_tenant_policy (V9) recreated to admit inbox rows.
--      The original policy required EVERY files row to sit under a
--      visible client file (EXISTS on client_files), which would make a
--      NULL-client-file row invisible/unwritable to the runtime role.
--      The widened policy keeps the same tenant + client-file + folder
--      checks for normal rows and adds `(client_file_id IS NULL OR …)`
--      in both USING and WITH CHECK: a firm-level inbox row is visible
--      inside its own tenant and can only be inserted when its own
--      tenant matches the GUC — it can never point into another tenant.
--
--   No new tables, no new grants, no lifecycle-status change, no
--   destructive rewrite: two ALTER … DROP NOT NULL (additive) and one
--   policy recreation (idempotent via DROP POLICY IF EXISTS + CREATE).
--
-- Compatibility notes (verified against the live schema before shipping):
--   - The NOT NULL drop is purely additive for existing rows (all carry a
--     value); no backfill, no lock beyond the standard ALTER TABLE ACCESS
--     EXCLUSIVE moment.
--   - `idx_files_client_file` (V1) stays a plain non-unique index on the
--     now-nullable column — NULLs simply don't match it.
--   - The app migrator runs as superuser (BYPASSRLS), so the policy text
--     only gates the runtime `haawks_app` role; both roles keep working.
--   - capture-service reads `files` through the same GUC-scoped policy;
--     inbox rows (client_file_id NULL, tenant-scoped) remain visible to
--     their own tenant's pipeline and invisible to others — the
--     client-matching step then assigns the client.

BEGIN;

-- 1. A firm's inbox document has no client file.
ALTER TABLE tenant_common.files
    ALTER COLUMN client_file_id DROP NOT NULL;

-- 2. Its capture registration has no client file either.
ALTER TABLE tenant_common.document_captures
    ALTER COLUMN client_file_id DROP NOT NULL;

-- 3. Admit the NULL-client-file rows to the tenant view (USING + WITH CHECK),
--    keeping every original check for normal rows.
DROP POLICY IF EXISTS files_tenant_policy ON tenant_common.files;
CREATE POLICY files_tenant_policy ON tenant_common.files AS PERMISSIVE FOR ALL
USING (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND (client_file_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.client_files cf
        WHERE cf.id = files.client_file_id
          AND cf.tenant_id = files.tenant_id
          AND cf.firm_id = files.firm_id
    ))
    AND (folder_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.folders_tenant_v f
        WHERE f.id = files.folder_id
    ))
)
WITH CHECK (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND (client_file_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.client_files cf
        WHERE cf.id = files.client_file_id
          AND cf.tenant_id = files.tenant_id
          AND cf.firm_id = files.firm_id
    ))
    AND (folder_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.folders_tenant_v f
        WHERE f.id = files.folder_id
    ))
);

COMMIT;
