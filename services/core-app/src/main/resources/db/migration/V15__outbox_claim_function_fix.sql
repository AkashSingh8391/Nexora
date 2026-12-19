-- V12: fix claim_outbox_events (V11's version failed on first call).
--
-- V11 declared the claim function's 8th output column as `next_attempt_at`,
-- the SAME name as the table column it stamps. In plpgsql, an output
-- column becomes a local variable, so the body's `SET next_attempt_at = now()`
-- target became ambiguous ("could refer to either a PL/pgSQL variable or a
-- table column") and the function errored on every invocation.
--
-- Fix: rename the output column to `claimed_at` (the claim stamp, which is
-- what the dispatcher reads). The body now unambiguously targets the table
-- column `next_attempt_at`; the claim still stamps it to now() to power the
-- 10-minute stale re-claim window. finish_outbox_event is unchanged (its
-- `claimed_at` parameter never collided with a table column).
--
-- The return type changes (output column renamed), which CREATE OR REPLACE
-- cannot do — PostgreSQL requires a DROP first. Safe: the only consumer is
-- the OutboxEventStore.claimBatch call, which is updated to the same shape.
DROP FUNCTION IF EXISTS tenant_common.claim_outbox_events(INTEGER);
CREATE FUNCTION tenant_common.claim_outbox_events(max_rows INTEGER)
RETURNS TABLE (
    event_id       UUID,
    tenant_id      UUID,
    aggregate_type VARCHAR,
    aggregate_id   UUID,
    event_type     VARCHAR,
    payload        JSONB,
    retry_count    INTEGER,
    claimed_at     TIMESTAMPTZ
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

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_outbox_events(INTEGER)
                OWNER TO nexora_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign claim function ownership to nexora_migrator';
        END;
    END IF;
END
$$;

REVOKE EXECUTE ON FUNCTION tenant_common.claim_outbox_events(INTEGER) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_common.claim_outbox_events(INTEGER) TO nexora_app;
GRANT EXECUTE ON FUNCTION tenant_common.claim_outbox_events(INTEGER) TO nexora_migrator;
