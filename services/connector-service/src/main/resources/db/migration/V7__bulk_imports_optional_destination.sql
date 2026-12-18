-- V7: matching-driven backfill — the run's destination client file is now
-- optional.
--
-- Why: the PRD flow (§6.6 backfill + §7.1 matching) no longer files every
-- imported document into a single pre-selected client file. A
-- CONNECTOR_BACKFILL run started WITHOUT a destination captures its items
-- unassigned (files.client_file_id NULL — already permitted since core V32,
-- the general-inbox lane) and the capture pipeline's own matching +
-- confidence evaluation decides each document's client: high-confidence
-- single-client matches auto-file; everything else lands in the staff
-- review queue. A run started WITH a destination (the manual/exception
-- lane) behaves exactly as before.
--
-- Additive only: one ALTER … DROP NOT NULL on a column every legacy row
-- already fills. No backfill, no data change, no policy change — the
-- tenant RLS policy on bulk_imports checks tenant_id, not
-- client_file_id (V2), and the V34 firm-scope policy checks firm_id.
BEGIN;

ALTER TABLE tenant_common.bulk_imports
    ALTER COLUMN client_file_id DROP NOT NULL;

COMMIT;
