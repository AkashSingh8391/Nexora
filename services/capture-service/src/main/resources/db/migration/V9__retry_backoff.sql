-- =============================================================================
-- V9 (capture-service): delayed retry backoff + attempt history.
--
-- H2 of the Week-4 task: the retryable-failure path re-queued a job to QUEUED
-- IMMEDIATELY, so the drain / next-claim re-drove it with no pause — a transient
-- Wasabi/DB outage became a tight re-process loop. This adds:
--
--   1. `document_processing_jobs.next_retry_at` — the earliest moment a re-queued
--      (status='QUEUED') job is eligible to be claimed again. The claim paths
--      (Kotlin `claimJob` / `claimNextQueuedJob`, the portable H2 drain, and the
--      native drain-claim function re-created here) gate QUEUED rows on
--      `next_retry_at IS NULL OR next_retry_at <= now()`. Freshly-accepted jobs
--      and drained crash-recovery rows leave it NULL → always eligible; only a
--      backoff re-queue stamps it.
--
--   2. `document_processing_job_attempts` — one row per processing attempt, so a
--      job's retry history (reason, terminal?, when) is preserved rather than
--      collapsed into the single `last_error` / `retries` counters. The counters
--      are the quick state; this table is the ordered audit trail.
--
-- No existing business rule, threshold or confidence score is changed. This is
-- scheduling + observability plumbing only.
-- =============================================================================

-- ── 1. the backoff eligibility column ──────────────────────────────────────
ALTER TABLE tenant_common.document_processing_jobs
    ADD COLUMN IF NOT EXISTS next_retry_at TIMESTAMPTZ;

-- ── 2. the attempt-history table ───────────────────────────────────────────
CREATE TABLE IF NOT EXISTS tenant_common.document_processing_job_attempts (
    id                 UUID PRIMARY KEY,
    tenant_id          UUID NOT NULL,
    firm_id            UUID NOT NULL,
    event_id           VARCHAR(128) NOT NULL,
    attempt_number     INTEGER NOT NULL,
    outcome            VARCHAR(20) NOT NULL,
    reason             TEXT,
    occurred_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_dpja_outcome CHECK (outcome IN
        ('PROCESSING','RETRY','PROCESSED','FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_dpja_event
    ON tenant_common.document_processing_job_attempts (tenant_id, event_id, occurred_at);

-- ── 3. re-create the drain-claim function to respect next_retry_at ────────
-- V8 owns the function body; we keep its exact shape (d_* output columns,
-- SECURITY DEFINER, BYPASSRLS ownership, least-privilege EXECUTE) and add the
-- backoff gate to the QUEUED predicate. CREATE OR REPLACE so a migrated DB
-- (already at V8) picks up the new eligibility rule in place.

CREATE OR REPLACE FUNCTION tenant_common.claim_stale_capture_jobs(max_rows INTEGER, stale_after_ms INTEGER)
RETURNS TABLE (
    d_event_id        VARCHAR,
    d_tenant_id       UUID,
    d_firm_id         UUID,
    d_document_id     UUID,
    d_client_file_id  UUID,
    d_expected_sha256 VARCHAR,
    d_verified_sha256 VARCHAR,
    d_status          VARCHAR,
    d_retries         INTEGER,
    d_last_error      TEXT,
    d_enqueued_at     TIMESTAMPTZ,
    d_started_at      TIMESTAMPTZ,
    d_finished_at     TIMESTAMPTZ
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    UPDATE tenant_common.document_processing_jobs j
    SET    status = 'PROCESSING',
           started_at = now(),
           next_retry_at = NULL
    WHERE  j.id IN (
        SELECT p.id
        FROM (
            SELECT id
            FROM tenant_common.document_processing_jobs
            WHERE  (status = 'PROCESSING' AND started_at IS NOT NULL
                    AND started_at < now() - (stale_after_ms::text || ' milliseconds')::interval)
               OR  (status = 'QUEUED' AND (next_retry_at IS NULL OR next_retry_at <= now()))
            ORDER BY enqueued_at, id
            LIMIT max_rows
            FOR UPDATE
        ) p
    )
    RETURNING j.event_id, j.tenant_id, j.firm_id, j.document_id,
               j.client_file_id, j.expected_sha256, j.verified_sha256,
               j.status, j.retries, j.last_error, j.enqueued_at,
               j.started_at, j.finished_at;
END;
$$;

-- Re-assert the V8 ownership + least-privilege posture (idempotent; the DO
-- guards tolerate a restricted DBA, exactly as V8 did).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER)
                OWNER TO haawks_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign drain claim function ownership to haawks_migrator';
        END;
    END IF;
END
$$;

REVOKE EXECUTE ON FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER) TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER) TO haawks_migrator;
    END IF;
END
$$;

-- ── RLS on the new attempts table (same shape as V1/V5) ────────────────────
ALTER TABLE tenant_common.document_processing_job_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_processing_job_attempts FORCE ROW LEVEL SECURITY;

CREATE POLICY document_processing_job_attempts_tenant_policy
    ON tenant_common.document_processing_job_attempts AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants: DML for the runtime role, full for the migrator (V1–V8 floor).
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_processing_job_attempts
    TO haawks_app, haawks_migrator;
