-- =============================================================================
-- V8 (capture-service): D-017 drain-claim fix — redefine
-- tenant_common.claim_stale_capture_jobs correctly.
--
-- V7's first edition of this function has TWO latent defects that only
-- surface at the first CALL (plpgsql compiles the body lazily, and Flyway
-- "succeeds" applying V7 because CREATE FUNCTION does not type-check the
-- body):
--
--   1. COLUMN SHADOWING — every RETURNS TABLE column becomes a plpgsql
--      local variable of that name, and a plpgsql variable of the same
--      name as a table column makes the qualified DML references
--      ("j.status" in RETURNING, "status"/"started_at"/"enqueued_at" in the
--      WHERE/ORDER BY) resolve ambiguously:
--          ERROR: column reference "status" is ambiguous
--            It could refer to either a PL/pgSQL variable or a table column.
--      The V11 outbox claim dodged this by accident (its output names
--      happened not to collide with the columns it referenced unqualified).
--      Fix: prefix EVERY output column with `d_` so no plpgsql variable
--      name equals any table column name — zero shadowing anywhere in the
--      body or RETURNING. The Kotlin caller aliases them back
--      (`d_status AS status, …`) so the shared row mapper is unchanged.
--
--   2. `make_interval(millis => …)` — PostgreSQL's `make_interval` has NO
--      `millis` named argument (its args are years/months/weeks/days/hours/
--      mins/secs + the _frac forms). Replaced with a portable, exact
--      millisecond interval: `(stale_after_ms::text || ' milliseconds')::interval`.
--
-- V7 remains in history (its checksum is unchanged); this V8 DROPs and
-- re-CREATEs the same function so the shared DB (already at V7) is repaired
-- in place. Idempotent + guarded-ownership, mirroring V11's least-privilege
-- posture (SECURITY DEFINER, owned by nexora_migrator/BYPASSRLS, EXECUTE to
-- exactly nexora_app + nexora_migrator, never PUBLIC).
-- =============================================================================

DROP FUNCTION IF EXISTS tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER);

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
           started_at = now()
    WHERE  j.id IN (
        SELECT p.id
        FROM (
            SELECT id
            FROM tenant_common.document_processing_jobs
            WHERE  (status = 'QUEUED')
               OR  (status = 'PROCESSING' AND started_at IS NOT NULL
                    AND started_at < now() - (stale_after_ms::text || ' milliseconds')::interval)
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
-- nexora_migrator (V9). Guarded so a restricted DBA degrades to "owned by
-- the DBA role" (still BYPASSRLS / superuser in the local shared-DB setup) —
-- identical posture to V11.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER)
                OWNER TO nexora_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign drain claim function ownership to nexora_migrator';
        END;
    END IF;
END
$$;

-- Least privilege: EXECUTE to exactly the two roles, never PUBLIC.
REVOKE EXECUTE ON FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER) TO nexora_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_stale_capture_jobs(INTEGER, INTEGER) TO nexora_migrator;
    END IF;
END
$$;
