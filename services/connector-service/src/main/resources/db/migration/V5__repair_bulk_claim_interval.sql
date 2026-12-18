-- PostgreSQL has no millis parameter for make_interval. Preserve millisecond precision.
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
                        OR claimed_at < now() - interval '1 millisecond' * stale_after_ms))
               OR  (status = 'FAILED' AND attempts < max_attempts
                    AND (claimed_at IS NULL OR claimed_at < now() - interval '1 millisecond' * stale_after_ms)
                  AND last_error LIKE 'STORAGE\_%' ESCAPE '\')
            ORDER BY created_at, id
            LIMIT max_rows
            FOR UPDATE SKIP LOCKED
        ) p
    )
    RETURNING i.id AS d_item_id, i.tenant_id AS d_tenant_id,
              i.firm_id AS d_firm_id, i.import_id AS d_import_id;
END;
$$;
