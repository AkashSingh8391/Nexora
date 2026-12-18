-- =============================================================================
-- V1 (capture-service): document_processing_jobs — the background processing
-- queue for DOCUMENT_CAPTURED events.
--
-- Shared-database / shared-schema rules (HDC-ARCH-002 §15): one Postgres,
-- one `tenant_common` schema; ownership is per-row (`tenant_id`), and RLS
-- ENABLE + FORCE keyed on the session GUC `app.current_tenant` is the
-- independent second layer (an empty GUC matches zero rows — fail closed).
--
-- capture-service keeps its OWN flyway history table
-- (flyway_capture_service_history), so this file lives ONLY in this
-- service's migration set; core-app / identity never see it.
-- =============================================================================

CREATE SCHEMA IF NOT EXISTS tenant_common;

CREATE TABLE IF NOT EXISTS tenant_common.document_processing_jobs (
    id                 UUID PRIMARY KEY,
    event_id           VARCHAR(128) NOT NULL,
    tenant_id          UUID NOT NULL,
    firm_id            UUID NOT NULL,
    document_id        UUID NOT NULL,
    client_file_id     UUID,
    expected_sha256    VARCHAR(64),
    verified_sha256    VARCHAR(64),
    status             VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    retries            INTEGER NOT NULL DEFAULT 0,
    last_error         TEXT,
    enqueued_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    started_at         TIMESTAMPTZ,
    finished_at        TIMESTAMPTZ
);

-- Duplicate prevention: one job row per (tenant, event occurrence). The
-- worker does a plain INSERT; a replayed/concurrent event violates this
-- constraint (SQLState 23505 on both PostgreSQL and H2-in-PostgreSQL-mode,
-- which is what keeps the duplicate check portable) and the store treats
-- that as an already-accepted no-op instead of a double-processing.
CREATE UNIQUE INDEX IF NOT EXISTS idx_dpj_tenant_event
    ON tenant_common.document_processing_jobs (tenant_id, event_id);

-- The drain path scans the still-QUEUED rows oldest-first.
CREATE INDEX IF NOT EXISTS idx_dpj_queue
    ON tenant_common.document_processing_jobs (status, enqueued_at);

-- ── RLS: same shape as V9 (core-app) policies ─────────────────────────────
ALTER TABLE tenant_common.document_processing_jobs ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_processing_jobs FORCE ROW LEVEL SECURITY;

CREATE POLICY document_processing_jobs_tenant_policy
    ON tenant_common.document_processing_jobs AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants follow the V9 floor: the runtime role gets DML on tenant_common
-- (idempotent — a re-run on a DB where V9 already granted them is a no-op
-- that just re-asserts the same privilege floor).
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_processing_jobs
    TO haawks_app, haawks_migrator;
