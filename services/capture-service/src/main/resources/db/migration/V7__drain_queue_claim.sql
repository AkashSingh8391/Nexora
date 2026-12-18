-- =============================================================================
-- V7 (capture-service): cross-tenant drain claim for document_processing_jobs
-- (D-017 — the scheduled drain runner has no acting tenant of its own).
--
-- The drain recovers QUEUED jobs a crashed/mis-booted worker left behind.
-- It runs on a scheduler thread with NO [TenantContext] bound, so a plain
-- tenant-scoped `SELECT … WHERE status='QUEUED'` sees ZERO rows under
-- RLS-FORCE (the empty GUC is fail-closed) — exactly what the 2026-12-08 UI
-- audit observed ("no drain ticks" with CAPTURE_DRAIN_ENABLED=true).
--
-- The claim primitive is therefore a SECURITY DEFINER function, following
-- core-app's V11 outbox-dispatch idiom VERBATIM:
--   - SECURITY DEFINER functions execute with their OWNER's RLS posture.
--     Owned by haawks_migrator (BYPASSRLS, per V9's credential separation;
--     the superuser in the local dev shared-DB setup), the bypass is scoped
--     to this one function: it can ONLY claim rows of
--     tenant_common.document_processing_jobs and nothing else. No other
--     table's policy is weakened; the runtime role (haawks_app) keeps its
--     ordinary DML, still RLS-gated to its own tenant everywhere else.
--   - The function flips QUEUED → PROCESSING with the SAME status guard the
--     per-tenant [ProcessingJobStore.claimJob] uses (single UPDATE, the
--     winner's row count = 1, a racing claimant sees 0 → the row was taken).
--     The drain runner then binds TenantContext to the CLAIMED row's
--     tenant/firm and runs the exact per-tenant processing path
--     (DocumentCaptureProcessingService.processJob) — the function only
--     CROSSES tenants for the claim; all document processing stays
--     strictly tenant-scoped.
--   - Stale-claim recovery (V11's rule): a PROCESSING row whose started_at
--     is older than [STALE_AFTER_MS] is reclaimed — a worker crash mid-job
--     cannot wedge the queue; the re-claim re-stamps started_at, and the
--     claimant's later processing is idempotent (the store's UNIQUE index +
--     the OCR step's existsForEvent guard make a re-drive a no-op where it
--     should be).
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.claim_stale_capture_jobs(max_rows INTEGER, stale_after_ms INTEGER)
RETURNS TABLE (
    event_id        VARCHAR,
    tenant_id       UUID,
    firm_id         UUID,
    document_id     UUID,
    client_file_id  UUID,
    expected_sha256 VARCHAR,
    verified_sha256 VARCHAR,
    status          VARCHAR,
    retries         INTEGER,
    last_error      TEXT,
    enqueued_at     TIMESTAMPTZ,
    started_at      TIMESTAMPTZ,
    finished_at     TIMESTAMPTZ
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    UPDATE tenant_common.document_processing_jobs j
    SET    status = 'PROCESSING',
           started_at = now()
    WHERE  j.id IN (
        SELECT p.id
        FROM (
            SELECT id
            FROM tenant_common.document_processing_jobs
            WHERE  (status = 'QUEUED')
               OR  (status = 'PROCESSING' AND started_at IS NOT NULL
                    AND started_at < now() - make_interval(millis => stale_after_ms))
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

-- Ownership: the function must run with BYPASSRLS, i.e. be owned by
-- haawks_migrator (V9). When Flyway runs as a DBA role (shared/dev DBs
-- where the DBA user is the connection role) the function lands owned by
-- that role; hand ownership to the migrator when it exists and the creator
-- can. Guarded, so a restricted DBA degrades to "owned by the DBA role"
-- (still BYPASSRLS / superuser in that setup) — identical to V11's posture.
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

-- Least privilege: EXECUTE to exactly the two roles, never PUBLIC.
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
