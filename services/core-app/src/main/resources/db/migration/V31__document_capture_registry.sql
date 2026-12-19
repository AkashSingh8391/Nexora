-- V31 — Sprint 4: document capture registry.
--
-- The future document-processing pipeline (OCR / metadata extraction / AI
-- classification — all OUT of scope for the capture step) polls this table
-- for documents that were uploaded and verified. This migration adds ONLY
-- the registry; the pipeline itself is a later sprint.
--
--   1. tenant_common.document_captures
--      One row per captured (document_id, version). A fresh upload lands as
--      PENDING; the capture step verifies the document record exists and the
--      stored object is accessible, then flips the row to CAPTURED (or
--      FAILED with last_error). The (document_id, version) unique index is
--      the duplicate-registration guard: the registration INSERT runs
--      ON CONFLICT DO NOTHING, so a re-upload of the same document+version
--      cannot register twice or emit a second capture event.
--
--      upload_source records WHERE the upload came from (today the single
--      client-file upload API; a future OCR-capture or import channel would
--      add its own value). uploaded_by is the acting user from the verified
--      JWT, so the registry is tenant + firm scoped exactly like `files`.
--
--      consumed_at is the claim slot the FUTURE processing pipeline uses:
--      it claims a row by stamping consumed_at, so "ready for processing"
--      is queryable without a schema change later (queue index below).
--
--   2. RLS (V25/V26 convention: text-compare + FORCE, matching V24's
--      convergence of every tenant table onto the FORCE posture). The
--      runtime role is nexora_app (NOBYPASSRLS, non-owner); the migrator
--      role owns the table and is exempt, as with every other tenant table.
--
-- No destructive changes; idempotent (IF NOT EXISTS / DROP POLICY IF
-- EXISTS), so re-running is a no-op.
BEGIN;

CREATE TABLE IF NOT EXISTS tenant_common.document_captures (
    id               UUID PRIMARY KEY,
    tenant_id        UUID NOT NULL REFERENCES public.tenants(id),
    firm_id          UUID NOT NULL REFERENCES tenant_common.firms(id),
    -- The document (files.id) + its version at capture time. A version-bump
    -- re-upload produces a NEW row for the new version; the old capture stays
    -- as history.
    document_id      UUID NOT NULL REFERENCES tenant_common.files(id),
    client_file_id   UUID NOT NULL,
    -- Client id (client_files.client_id → tenant_common.clients, rewired in
    -- V21). Kept denormalised so the registry is self-describing for the
    -- processing pipeline without a join.
    client_id        UUID,
    version          INTEGER NOT NULL,
    original_name    VARCHAR(500) NOT NULL,
    mime_type        VARCHAR(100),
    size_bytes       BIGINT,
    sha256           VARCHAR(64),
    storage_key      VARCHAR(500) NOT NULL,
    storage_backend  VARCHAR(50) NOT NULL DEFAULT 'wasabi',
    -- Upload source: which channel produced this document + who uploaded it.
    uploaded_by      UUID,
    upload_source    VARCHAR(50) NOT NULL DEFAULT 'client_file_upload',
    -- Capture status machine (separate from the V28 document-lifecycle
    -- status on files: PENDING/CAPTURED/FAILED is capture-pipeline state,
    -- never the file's REQUESTED/RECEIVED/… lifecycle).
    status           VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'CAPTURED', 'FAILED')),
    last_error       TEXT,
    registered_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    captured_at      TIMESTAMPTZ,
    -- Claim slot for the future processing pipeline (NULL = not yet claimed).
    consumed_at      TIMESTAMPTZ,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Duplicate-registration guard: one live capture per (document, version).
CREATE UNIQUE INDEX IF NOT EXISTS idx_document_captures_doc_version
    ON tenant_common.document_captures(document_id, version);

-- Work-queue index: the future pipeline claims un-consumed CAPTURED rows,
-- oldest first. (PENDING rows the capture step didn't finish verifying land
-- here too, so a re-run can sweep them.)
CREATE INDEX IF NOT EXISTS idx_document_captures_queue
    ON tenant_common.document_captures(status, registered_at)
    WHERE status IN ('CAPTURED', 'PENDING') AND consumed_at IS NULL;

-- RLS: V25/V26 text-compare + FORCE (a FORCE-enabled tenant table, matching
-- the V24 posture every other tenant_common table converged onto).
ALTER TABLE tenant_common.document_captures ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_captures FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS document_captures_tenant_policy ON tenant_common.document_captures;
CREATE POLICY document_captures_tenant_policy ON tenant_common.document_captures AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants: re-assert explicitly for this table (V9's default privileges only
-- cover tables created before that statement ran — same posture as V26).
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_captures TO nexora_app;
GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.document_captures TO nexora_migrator;

COMMIT;
