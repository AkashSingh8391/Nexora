-- =============================================================================
-- V14 (capture-service): cross-tenant recovery claim for STRANDED captured
-- documents — live files that entered the processing pipeline (a
-- `document_processing_jobs` row reached PROCESSED or terminal FAILED) but
-- never got a `document_classification` row, so the downstream
-- classification → confidence → Staff Review Queue chain never ran for them.
--
-- This is the historical strand the forward fix (OCR "unreadable" announcement,
-- OcrCompletedPublisher.publishUnreadable) prevents going forward: when the
-- OCR lane was disabled (the default) or the OCR engine failed terminally,
-- the pipeline published NO `OCR_COMPLETED` event, so the document stayed in
-- the General Inbox with no classification / confidence / queue row — a
-- silent strand with no human-visible error. The drain re-drives each claimed
-- document through the pipeline's OWN entry points (classification, then
-- confidence) with a text-less event: the metadata stage parks PENDING, the
-- classifier yields UNCLASSIFIED / UNMATCHED, and the confidence stage
-- enqueues the document as needing a human — the intended "failed docs
-- surface for review" behaviour. No OCR threshold or matching floor is
-- touched.
--
-- The claim runs on a scheduler thread with NO [TenantContext] bound (the
-- D-017 drain posture, V10/V12): a plain tenant-scoped scan fails closed to
-- zero rows under RLS-FORCE, so the primitive is a SECURITY DEFINER
-- function, owned by haawks_migrator (BYPASSRLS) — the bypass is scoped to
-- exactly this claim and nothing else. It is READ-ONLY on
-- `document_processing_jobs` / `document_classification` / `files` (their
-- owning stages remain the sole writers; the re-drive's upserts are
-- idempotent, latest-wins). A repeated claim is a safe no-op once the
-- document has a classification row. Bounded by a LIVE `files` row so a
-- soft-deleted document is not re-driven.
--
-- Portable SQL on H2 (test profile, no PL/pgSQL): the caller's portable
-- branch runs the identical rule in plain SQL — H2 has no RLS layer, so a
-- tenant-less read is safe there; on PostgreSQL the function branch is the
-- only one that runs (the same native-claim probe as V10/V12 use).
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.claim_unclassified_captured_docs(max_rows INTEGER)
RETURNS TABLE (
    d_tenant_id                UUID,
    d_firm_id                  UUID,
    d_document_id              UUID,
    d_client_file_id           UUID,
    d_last_error               TEXT
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    SELECT f.tenant_id, f.firm_id, f.id, f.client_file_id,
           -- The most recent FAILED job's last_error, when one exists: the
           -- drain surfaces it on the document_metadata row (FAILED) so the
           -- confidence stage carries it into the review-queue item as a
           -- clear, staff-visible error message. NULL for the OCR-off strand
           -- (PROCESSED, no error) — those get the honest UNCLASSIFIED /
           -- UNMATCHED treatment instead.
           (SELECT j.last_error
            FROM tenant_common.document_processing_jobs j
            WHERE j.tenant_id = f.tenant_id AND j.document_id = f.id
              AND j.status = 'FAILED' AND j.last_error IS NOT NULL
            ORDER BY j.finished_at DESC, j.id DESC
            LIMIT 1) AS d_last_error
    FROM tenant_common.files f
    WHERE f.deleted_at IS NULL
      -- Entered the pipeline: a job for this (tenant, document) reached a
      -- terminal-ish state. PROCESSED = OCR was skipped / the doc was
      -- verified but never classified (the OCR-off strand). FAILED = the OCR
      -- engine failed terminally. In-flight QUEUED / PROCESSING rows are
      -- EXCLUDED — a healthy worker is still doing the job.
      AND EXISTS (SELECT 1 FROM tenant_common.document_processing_jobs j
                  WHERE j.tenant_id = f.tenant_id AND j.document_id = f.id
                    AND j.status IN ('PROCESSED', 'FAILED'))
      -- Still stranded: no classification row yet.
      AND NOT EXISTS (SELECT 1 FROM tenant_common.document_classification c
                      WHERE c.tenant_id = f.tenant_id AND c.document_id = f.id)
    ORDER BY f.uploaded_at, f.id
    LIMIT max_rows;
END;
$$;

-- Ownership: the claim reads across every tenant's pipeline rows, so it
-- must run with BYPASSRLS, i.e. be owned by haawks_migrator. When Flyway
-- runs as a DBA role the function lands owned by that role; hand ownership
-- to the migrator when it exists and the creator can (guarded, mirroring
-- the V10/V12 claim-function posture).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_unclassified_captured_docs(INTEGER)
                OWNER TO haawks_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign unclassified-capture claim function ownership to haawks_migrator';
        END;
    END IF;
END
$$;

-- Least privilege: EXECUTE to exactly the two roles, never PUBLIC.
REVOKE EXECUTE ON FUNCTION tenant_common.claim_unclassified_captured_docs(INTEGER) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_app') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_unclassified_captured_docs(INTEGER) TO haawks_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'haawks_migrator') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_unclassified_captured_docs(INTEGER) TO haawks_migrator;
    END IF;
END
$$;
