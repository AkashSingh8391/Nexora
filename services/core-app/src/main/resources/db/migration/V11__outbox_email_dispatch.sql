-- V11: outbox email dispatch state.
--
-- outbox_events (V1) was created as the durable, transactional half of the
-- outbox pattern, but had no dispatcher and no dispatch state: a row's only
-- status was `published`. This adds the columns the dispatcher needs and the
-- cross-tenant claim/finish functions it runs.
--
-- RLS: outbox_events keeps its forced tenant policy (V9) — an application
-- connection can only ever read/write ITS tenant's rows, and the invitation
-- insert happens inside the tenant-scoped team-request transaction. The
-- dispatcher is a SYSTEM job that must claim pending rows across tenants
-- (it has no tenant context of its own), so it works through the two
-- SECURITY DEFINER functions below. They are owned by the migrator role
-- (BYPASSRLS, per V9's credential separation) and a SECURITY DEFINER
-- function executes with its OWNER's RLS posture, so the bypass is scoped
-- to outbox_events dispatch only; no other table's policy is weakened.
--
-- Status lifecycle:
--   PENDING -> PROCESSING -> SENT          (delivered)
--   PROCESSING -> RETRY -> PROCESSING -> SENT   (transient provider failure;
--                                            next_attempt_at carries backoff)
--   PROCESSING -> FAILED                   (max retries exhausted; last_error
--                                            kept for investigation)
--   PROCESSING -> SKIPPED                  (event cannot be delivered:
--                                            unknown type / malformed payload;
--                                            terminal, never retried)
-- A PENDING event whose provider is intentionally disabled stays PENDING:
-- it will be delivered once the provider is configured, and the admin can
-- meanwhile hand off credentials via the existing first-password flow.
--
-- Idempotency: a partial UNIQUE index enforces at most ONE unprocessed
-- invitation event per (event_type, aggregate_id) — re-inviting the same
-- member can never enqueue two live emails. SENT / FAILED / SKIPPED rows
-- drop out of the index.
--
-- Stale claims: a PROCESSING row whose claim stamp (next_attempt_at) is older
-- than 10 minutes is reclaimed — a dispatcher crash mid-send cannot wedge an
-- event, and delivery de-duplicates because a claimed row is no longer
-- PENDING/RETRY while being processed.
--
-- Idempotent (IF NOT EXISTS / guarded DML) so it is safe to re-run in the
-- shared-DB setup where both services apply migrations out of order.
ALTER TABLE tenant_common.outbox_events
    ADD COLUMN IF NOT EXISTS status VARCHAR(20) NOT NULL DEFAULT 'PENDING';
ALTER TABLE tenant_common.outbox_events
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ;

-- Backfill: rows that were already published are SENT; the rest stay PENDING
-- (the column default).
UPDATE tenant_common.outbox_events
SET    status = 'SENT'
WHERE  published AND status = 'PENDING';

CREATE UNIQUE INDEX IF NOT EXISTS idx_outbox_unprocessed_event
    ON tenant_common.outbox_events(event_type, aggregate_id)
    WHERE published = FALSE AND status NOT IN ('FAILED', 'SKIPPED');

-- Claim up to max_rows undispatched events, oldest first, atomically
-- flipping them PENDING/RETRY (or stale-PROCESSING) -> PROCESSING and
-- stamping next_attempt_at as the claim time. Single statement: two
-- concurrent claimants serialise on row locks, and READ COMMITTED re-checks
-- the status predicate, so no event is ever claimed twice.
CREATE OR REPLACE FUNCTION tenant_common.claim_outbox_events(max_rows INTEGER)
RETURNS TABLE (
    event_id       UUID,
    tenant_id      UUID,
    aggregate_type VARCHAR,
    aggregate_id   UUID,
    event_type     VARCHAR,
    payload        JSONB,
    retry_count    INTEGER,
    next_attempt_at TIMESTAMPTZ
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    UPDATE tenant_common.outbox_events o
    SET    status = 'PROCESSING',
           next_attempt_at = now()
    WHERE  o.id IN (
        SELECT p.id
        FROM (
            SELECT id
            FROM tenant_common.outbox_events
            WHERE (status IN ('PENDING', 'RETRY')
                   AND (next_attempt_at IS NULL OR next_attempt_at <= now()))
               OR (status = 'PROCESSING'
                   AND next_attempt_at IS NOT NULL
                   AND next_attempt_at < now() - make_interval(mins => 10))
            ORDER BY created_at, id
            LIMIT max_rows
            FOR UPDATE
        ) p
    )
    RETURNING o.id, o.tenant_id, o.aggregate_type, o.aggregate_id,
               o.event_type, o.payload, o.retry_count, o.next_attempt_at;
END;
$$;

-- Terminal transition for one claimed event. `published` is set only for
-- SENT; RETRY/FAILED keep published = FALSE so the idempotency index keeps
-- treating a RETRY as live and a FAILED as terminal.
--
-- claimed_at guard: the dispatcher passes the claim stamp (next_attempt_at
-- as read at claim time). When it is supplied, the update applies ONLY if
-- the row still carries that stamp — a crashed dispatcher's orphaned claim
-- is reclaimed by a live one (stale-claim rule above, which re-stamps
-- next_attempt_at), and the orphan's late finish then no-ops instead of
-- clobbering the live dispatcher's in-flight state.
CREATE OR REPLACE FUNCTION tenant_common.finish_outbox_event(
    event_id     UUID,
    result       VARCHAR,
    error_msg    TEXT,
    next_attempt TIMESTAMPTZ DEFAULT NULL,
    claimed_at   TIMESTAMPTZ DEFAULT NULL
)
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    UPDATE tenant_common.outbox_events
    SET    status        = result,
           published     = (result = 'SENT'),
           published_at  = CASE WHEN result = 'SENT' THEN now() END,
           retry_count   = retry_count + CASE WHEN result IN ('RETRY', 'FAILED') THEN 1 ELSE 0 END,
           last_error    = CASE WHEN error_msg IS NOT NULL THEN error_msg ELSE last_error END,
           next_attempt_at = next_attempt
    WHERE  id = event_id
       AND  status = 'PROCESSING'
       AND  (claimed_at IS NULL
             OR next_attempt_at IS NOT NULL
             AND next_attempt_at = claimed_at);
END;
$$;

-- Ownership: the functions must run with BYPASSRLS, i.e. be owned by
-- haawks_migrator (V9). When Flyway runs as a DBA role (shared/dev DBs where
-- the DBA user is the connection role, per application.yml's flyway notes)
-- the functions land owned by that role; hand ownership to the migrator when
-- it exists and the creator can. Guarded, so a restricted DBA degrades to
-- "functions owned by the DBA role" (still BYPASSRLS in that setup).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_outbox_events(INTEGER)
                OWNER TO haawks_migrator;
            ALTER FUNCTION tenant_common.finish_outbox_event(UUID, VARCHAR, TEXT, TIMESTAMPTZ, TIMESTAMPTZ)
                OWNER TO haawks_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign outbox function ownership to haawks_migrator';
        END;
    END IF;
END
$$;

-- Least privilege.
--
-- The claim/finish functions are the ONLY cross-tenant door into
-- outbox_events: a SECURITY DEFINER function runs with its OWNER's RLS
-- posture (BYPASSRLS for the migrator owner; superuser in the dev shared-DB
-- setup where postgres creates them). That is exactly the privilege the
-- async dispatcher needs — it has no tenant context of its own and must
-- claim pending rows across tenants. The surface is bounded to outbox
-- dispatch: the functions touch no other table, and the runtime role keeps
-- V9's ordinary DML (SELECT/INSERT/UPDATE) on outbox_events, which RLS
-- gates to its own tenant for the in-transaction invitation insert.
--
-- EXECUTE goes to exactly two roles, never PUBLIC:
--   * haawks_app       — the runtime app role; drives the dispatcher.
--   * haawks_migrator  — DDL/maintenance; can also run dispatch by hand.
REVOKE EXECUTE ON FUNCTION tenant_common.claim_outbox_events(INTEGER) FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION tenant_common.finish_outbox_event(UUID, VARCHAR, TEXT, TIMESTAMPTZ, TIMESTAMPTZ) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_common.claim_outbox_events(INTEGER) TO haawks_app;
GRANT EXECUTE ON FUNCTION tenant_common.finish_outbox_event(UUID, VARCHAR, TEXT, TIMESTAMPTZ, TIMESTAMPTZ) TO haawks_app;
GRANT EXECUTE ON FUNCTION tenant_common.claim_outbox_events(INTEGER) TO haawks_migrator;
GRANT EXECUTE ON FUNCTION tenant_common.finish_outbox_event(UUID, VARCHAR, TEXT, TIMESTAMPTZ, TIMESTAMPTZ) TO haawks_migrator;
