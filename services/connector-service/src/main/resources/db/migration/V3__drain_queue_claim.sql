-- =============================================================================
-- V3 (connector-service): cross-tenant drain claim for bulk_import_items
-- (the scheduled drain runner has no acting tenant of its own).
--
-- The bulk-import drain recovers QUEUED items a crashed/restarted worker
-- left behind, plus RETRYABLE failed items under the attempt cap. It runs on
-- a scheduler thread with NO [TenantContext] bound, so a plain tenant-scoped
-- scan sees ZERO rows under RLS-FORCE (the empty GUC is fail-closed).
--
-- The claim primitive is a SECURITY DEFINER function, following
-- capture-service V7 / core-app V11 outbox-dispatch idiom VERBATIM:
--   - SECURITY DEFINER functions execute with their OWNER's RLS posture.
--     Owned by haawks_migrator (BYPASSRLS, per V9's credential separation;
--     the superuser in the local dev shared-DB setup), the bypass is scoped
--     to this one function: it can ONLY claim rows of
--     tenant_common.bulk_import_items and nothing else. No other table's
--     policy is weakened; the runtime role (haawks_app) keeps its ordinary
--     DML, still RLS-gated to its own tenant everywhere else.
--   - The function flips a stale-claimable item (QUEUED + stale claim, or
--     RETRYABLE FAILED under the attempt cap) by stamping a fresh
--     claimed_at, and RETURNS the claimed rows (id + tenant/firm) so the
--     drain runner binds TenantContext to the CLAIMED row's tenant/firm and
--     runs the exact per-tenant capture path. The function only CROSSES
--     tenants for the claim; all processing stays strictly tenant-scoped.
--   - Stale-claim recovery (V11's rule): a QUEUED row whose claimed_at is
--     older than [stale_after_ms] is reclaimable — a worker crash mid-item
--     cannot wedge the queue; the re-claim re-stamps claimed_at, and the
--     per-item content-hash de-dup + the outbox ON CONFLICT make a
--     re-drive a no-op where it should be.
--
-- The H2 test mirror has no PL/pgSQL: the store probes for this function
-- (information_schema.routines) and falls back to a portable SELECT +
-- guarded-UPDATE claim on H2 — the same native/portable split
-- capture-service's ProcessingJobStore uses.
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.claim_stale_bulk_items(max_rows INTEGER, stale_after_ms INTEGER, max_attempts INTEGER)
RETURNS TABLE (
    d_item_id       UUID,
    d_tenant_id     UUID,
    d_firm_id       UUID,
    d_import_id     UUID
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    UPDATE tenant_common.bulk_import_items i
    SET    claimed_at = now(),
           attempts   = i.attempts + 1,
           updated_at = now()
    WHERE  i.id IN (
        SELECT p.id
        FROM (
            SELECT id
            FROM tenant_common.bulk_import_items
            WHERE  (status = 'QUEUED' AND (claimed_at IS NULL
                        OR claimed_at < now() - make_interval(millis => stale_after_ms)))
               OR  (status = 'FAILED' AND attempts < max_attempts
                    AND last_error LIKE 'STORAGE\_%' ESCAPE '\')
            ORDER BY created_at, id
            LIMIT max_rows
            FOR UPDATE
        ) p
    )
    RETURNING i.id AS d_item_id, i.tenant_id AS d_tenant_id,
              i.firm_id AS d_firm_id, i.import_id AS d_import_id;
END;
$$;

-- Ownership: the function must run with BYPASSRLS, i.e. be owned by
-- haawks_migrator (V9). Guarded, so a restricted DBA degrades to "owned by
-- the DBA role" (still BYPASSRLS / superuser in that setup) — V11's posture.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_stale_bulk_items(INTEGER, INTEGER, INTEGER)
                OWNER TO haawks_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign bulk drain claim function ownership to haawks_migrator';
        END;
    END IF;
END
$$;

-- Least privilege: EXECUTE to exactly the two roles, never PUBLIC.
REVOKE EXECUTE ON FUNCTION tenant_common.claim_stale_bulk_items(INTEGER, INTEGER, INTEGER) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_stale_bulk_items(INTEGER, INTEGER, INTEGER) TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_stale_bulk_items(INTEGER, INTEGER, INTEGER) TO haawks_migrator;
    END IF;
END
$$;
