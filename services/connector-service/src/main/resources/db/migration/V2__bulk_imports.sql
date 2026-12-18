-- V2 (connector-service): F5 bulk archive import — the run + the durable
-- per-item work queue.
--
--   1. tenant_common.bulk_imports — one row per bulk-import / backfill
--      run (the F5 "reconciliation report" source-of-truth: the counters
--      are maintained by the worker so the report is one indexed read).
--
--   2. tenant_common.bulk_import_items — the durable per-item work queue.
--      One row per source item (ZIP entry / folder-relative path for F5,
--      source-record id for a connector backfill). UNIQUE(import_id,
--      item_key) is the resumability + de-duplication guard: a drained
--      re-drive reuses the existing rows, and content-hash
--      de-duplication (§6.8 "be de-duplicated by content hash against
--      everything already captured") is the item's SKIPPED outcome.
--
-- Both tables: V25/V26/V31 text-compare + FORCE RLS posture. Nothing here
-- touches the existing pipeline tables (files / document_captures /
-- outbox_events are written via the handoff transaction; this migration
-- only adds the queue + run tables and re-asserts the outbox write
-- grants the handoff depends on).
BEGIN;

-- ── 1) Bulk import runs ─────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS tenant_common.bulk_imports (
    id           UUID PRIMARY KEY,
    tenant_id    UUID NOT NULL REFERENCES public.tenants(id),
    firm_id      UUID NOT NULL REFERENCES tenant_common.firms(id),
    -- What the run came from: the ZIP/folder label for F5, or the
    -- connector source_type for a backfill run.
    source_name  VARCHAR(255),
    source_kind  VARCHAR(30) NOT NULL DEFAULT 'BULK'
        CHECK (source_kind IN ('BULK', 'CONNECTOR_BACKFILL')),
    -- Where the source bytes for this run live on this host: the staged
    -- ZIP path for a BULK run (`<stagingDir>/<importId>.zip` — deleted
    -- when the run goes terminal), NULL for a CONNECTOR_BACKFILL run
    -- (the bytes come from the source via the SPI, not from disk).
    source_path  VARCHAR(500),
    -- The destination client file EVERY captured item in this run lands
    -- in (the `files` row requires a client_file_id; §6.8 "the firm
    -- shall never be required to pre-organise an archive" → the run
    -- picks ONE destination and the pipeline's client-matching/refiling
    -- moves it on in later stages). Verified against the acting
    -- tenant+firm at create time; a foreign id finds nothing and the
    -- run is refused.
    client_file_id UUID NOT NULL,
    -- Run state: QUEUED (created, worker not started) → RUNNING →
    -- COMPLETED (every item reached a terminal state; failures are
    -- counted, not hidden) or FAILED (the run itself aborted — a
    -- per-item failure NEVER fails the run).
    status       VARCHAR(20) NOT NULL DEFAULT 'QUEUED'
        CHECK (status IN ('QUEUED', 'RUNNING', 'COMPLETED', 'FAILED')),
    -- Reconciliation counters (the report reads these + the item table).
    total        INTEGER NOT NULL DEFAULT 0,
    captured     INTEGER NOT NULL DEFAULT 0,
    skipped      INTEGER NOT NULL DEFAULT 0,
    failed       INTEGER NOT NULL DEFAULT 0,
    last_error   TEXT,
    started_at   TIMESTAMPTZ,
    finished_at  TIMESTAMPTZ,
    created_by   UUID,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- RLS: V25/V26/V31 text-compare + FORCE posture.
ALTER TABLE tenant_common.bulk_imports ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.bulk_imports FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS bulk_imports_tenant_policy ON tenant_common.bulk_imports;
CREATE POLICY bulk_imports_tenant_policy ON tenant_common.bulk_imports AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.bulk_imports TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.bulk_imports TO haawks_migrator;
    END IF;
END
$$;

-- ── 2) The durable per-item work queue ───────────────────────────────────
CREATE TABLE IF NOT EXISTS tenant_common.bulk_import_items (
    id           UUID PRIMARY KEY,
    import_id    UUID NOT NULL REFERENCES tenant_common.bulk_imports(id),
    tenant_id    UUID NOT NULL,
    firm_id      UUID NOT NULL,
    -- The source item's stable identity: the ZIP entry / folder-relative
    -- path (F5) or the source record id (backfill). The de-duplication
    -- key within a run.
    item_key     VARCHAR(700) NOT NULL,
    file_name    VARCHAR(500),
    mime_type    VARCHAR(100),
    size_bytes   BIGINT,
    -- sha256 of the source bytes (F5 always computes it up front; a
    -- streaming backfill may leave it NULL until the capture-time
    -- cross-check).
    sha256       VARCHAR(64),
    -- The CAPTURED document row's id (the item's `files` row; its
    -- client_file_id is the run's destination), filled as items complete.
    document_id  UUID,
    -- Item state: QUEUED → (worker) CAPTURED | SKIPPED | FAILED.
    -- CAPTURED means the files+captures+outbox transaction committed;
    -- the async pipeline consumption is the outbox/Kafka half.
    status       VARCHAR(20) NOT NULL DEFAULT 'QUEUED'
        CHECK (status IN ('QUEUED', 'CAPTURED', 'SKIPPED', 'FAILED')),
    last_error   TEXT,
    -- Claim slot: a worker stamps this at the start of an item so a
    -- crashed/restarted worker does not re-claim in-flight items
    -- (mirrors V31's document_captures.consumed_at convention). A QUEUED
    -- row with a STALE claimed_at is reclaimable; a RETRYABLE FAILED row
    -- is re-driven (attempts < the configured cap) — bounded re-drives.
    claimed_at   TIMESTAMPTZ,
    attempts     INTEGER NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_bulk_import_items UNIQUE (import_id, item_key)
);

CREATE INDEX IF NOT EXISTS idx_bulk_import_items_queue
    ON tenant_common.bulk_import_items(status, import_id, created_at);

-- RLS: same forced text-compare posture as every other tenant table.
ALTER TABLE tenant_common.bulk_import_items ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.bulk_import_items FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS bulk_import_items_tenant_policy ON tenant_common.bulk_import_items;
CREATE POLICY bulk_import_items_tenant_policy ON tenant_common.bulk_import_items AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.bulk_import_items TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.bulk_import_items TO haawks_migrator;
    END IF;
END
$$;

-- ── 3) outbox write access (re-asserted, V31-style) ─────────────────────
-- The capture handoff writes tenant_common.outbox_events (core V1/V11).
-- V9's ALL-TABLES grant already covers it for both roles; the explicit
-- re-assertion documents that connector-service depends on these writes.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE tenant_common.outbox_events TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE tenant_common.outbox_events TO haawks_migrator;
    END IF;
END
$$;

COMMIT;
