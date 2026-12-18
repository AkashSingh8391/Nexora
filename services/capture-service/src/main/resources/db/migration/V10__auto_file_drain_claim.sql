-- =============================================================================
-- V10 (capture-service): cross-tenant recovery claims for the high-confidence
-- lane — two claim functions for the auto-file drain.
--
-- CLAIM 1 — unfiled AUTO-processed documents (the §"high-confidence items
-- file automatically" lane): the confidence stage writes an AUTO_PROCESS row
-- and SKIPS the review queue on purpose (no human decision is required), so
-- `document_review_queue` and `document_filing` are BOTH absent for such a
-- document until a placement runs. The trigger is the Kafka
-- `DOCUMENT_CLASSIFIED` event; if that event is lost (a consumer down while
-- the message is delivered, a re-drive gap, or a crash between the confidence
-- write and the placement), the document sits in the General Inbox forever.
-- This claim is the source-of-truth drain: every AUTO_PROCESS confidence row
-- with no FILIED filing record, in every tenant, oldest first.
--
-- CLAIM 2 — classified documents with no confidence row at all (the
-- "lost event" case, observed live 2026-12-10: a document whose
-- classification row exists but whose confidence evaluation + review-queue
-- enqueue were lost — every uncertain document MUST reach the queue, so a
-- row that never got scored is a pipeline defect, not a terminal state):
-- the drain re-runs the confidence stage for it (which enqueues it when the
-- decision is human-actionable). The claim is bounded by the LIVE files row
-- (a soft-deleted document is not re-scored) so an unscor-able document
-- cannot loop the drain.
--
-- The claims run on a scheduler thread with NO [TenantContext] bound, exactly
-- the D-017 drain posture (V7/V8): a plain tenant-scoped scan would fail
-- closed to zero rows under RLS-FORCE, so the primitives are SECURITY
-- DEFINER functions, owned by haawks_migrator (BYPASSRLS) — the bypass is
-- scoped to exactly these claims and nothing else. They are READ-ONLY on
-- `document_confidence` and `document_classification` (their owning stages
-- remain the sole writers, and both upserts are idempotent); a racing or
-- repeated claim is harmless.
--
-- Portable SQL on H2 (test profile, no PL/pgSQL): the caller's portable
-- branch runs the identical rule in plain SQL — H2 has no RLS layer, so a
-- tenant-less read is safe there; on PostgreSQL the function branch is the
-- only one that runs (the same native-claim probe as V7/V8 use).
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.claim_unfiled_auto_processed_docs(max_rows INTEGER, max_attempts INTEGER)
RETURNS TABLE (
    d_tenant_id     UUID,
    d_firm_id       UUID,
    d_document_id   UUID,
    d_decision      VARCHAR
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    SELECT c.tenant_id, c.firm_id, c.document_id, c.decision
    FROM tenant_common.document_confidence c
    WHERE c.decision = 'AUTO_PROCESS'
      AND NOT EXISTS (SELECT 1 FROM tenant_common.document_filing f
                      WHERE f.tenant_id = c.tenant_id AND f.document_id = c.document_id
                        AND f.status = 'FILIED')
      -- Retry bound: a FAILED / EXCEPTION record that already exhausted
      -- `max_attempts` attempts is left for a human (the filing-location
      -- read surface shows the last error); PENDING (never attempted) and
      -- younger failures are retried.
      AND NOT EXISTS (SELECT 1 FROM tenant_common.document_filing f
                      WHERE f.tenant_id = c.tenant_id AND f.document_id = c.document_id
                        AND f.status IN ('FAILED','EXCEPTION')
                        AND f.attempts >= max_attempts)
      -- Only LIVE documents are placed — a soft-deleted source document is
      -- not re-driven (the claim stays bounded).
      AND EXISTS (SELECT 1 FROM tenant_common.files f
                  WHERE f.id = c.document_id AND f.tenant_id = c.tenant_id
                    AND f.firm_id = c.firm_id AND f.deleted_at IS NULL)
    ORDER BY c.updated_at, c.id
    LIMIT max_rows;
END;
$$;

CREATE OR REPLACE FUNCTION tenant_common.claim_unscored_classified_docs(max_rows INTEGER)
RETURNS TABLE (
    d_tenant_id                UUID,
    d_firm_id                  UUID,
    d_document_id              UUID,
    d_ocr_event_id             VARCHAR,
    d_classification_status    VARCHAR,
    d_matching_status          VARCHAR
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    SELECT cls.tenant_id, cls.firm_id, cls.document_id, cls.ocr_event_id,
           cls.classification_status, cls.matching_status
    FROM tenant_common.document_classification cls
    WHERE NOT EXISTS (SELECT 1 FROM tenant_common.document_confidence cf
                      WHERE cf.tenant_id = cls.tenant_id AND cf.document_id = cls.document_id)
      -- A LIVE source document, still in the owning firm (a soft-deleted or
      -- re-scoped document is NOT re-scored — the claim stays bounded).
      AND EXISTS (SELECT 1 FROM tenant_common.files f
                  WHERE f.id = cls.document_id AND f.tenant_id = cls.tenant_id
                    AND f.firm_id = cls.firm_id AND f.deleted_at IS NULL)
    ORDER BY cls.processed_at, cls.document_id
    LIMIT max_rows;
END;
$$;

-- Ownership: both claims read across every tenant's pipeline rows, so they
-- must run with BYPASSRLS, i.e. be owned by haawks_migrator. When Flyway
-- runs as a DBA role (shared/dev DBs where the DBA user is the connection
-- role) the functions land owned by that role; hand ownership to the
-- migrator when it exists and the creator can. Guarded, so a restricted DBA
-- degrades to "owned by the DBA role" (still BYPASSRLS / superuser in that
-- setup) — identical to the V7/V8 claim-function posture.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_unfiled_auto_processed_docs(INTEGER, INTEGER)
                OWNER TO haawks_migrator;
            ALTER FUNCTION tenant_common.claim_unscored_classified_docs(INTEGER)
                OWNER TO haawks_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign auto-file drain claim function ownership to haawks_migrator';
        END;
    END IF;
END
$$;

-- Least privilege: EXECUTE to exactly the two roles, never PUBLIC.
REVOKE EXECUTE ON FUNCTION tenant_common.claim_unfiled_auto_processed_docs(INTEGER, INTEGER) FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION tenant_common.claim_unscored_classified_docs(INTEGER) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_unfiled_auto_processed_docs(INTEGER, INTEGER) TO haawks_app;
        GRANT EXECUTE ON FUNCTION tenant_common.claim_unscored_classified_docs(INTEGER) TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_unfiled_auto_processed_docs(INTEGER, INTEGER) TO haawks_migrator;
        GRANT EXECUTE ON FUNCTION tenant_common.claim_unscored_classified_docs(INTEGER) TO haawks_migrator;
    END IF;
END
$$;
