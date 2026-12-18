-- =============================================================================
-- V2 (capture-service): document_metadata — structured extraction results for
-- OCR/text output (§2–§6 of the metadata-extraction task).
--
-- One row per (tenant, document) — the LATEST extraction wins on re-OCR. The
-- OCR-occurrence id and its sha256 record which occurrence populated the row
-- (idempotent: a replayed event refreshes the same row, `updated_at` bumps,
-- no duplicate records). Extraction status lives on THIS table
-- (PENDING/EXTRACTED/FAILED) — the V28 document lifecycle on `files` is
-- never touched (§11).
--
-- `metadata` / `provenance` are JSONB in PostgreSQL; on the H2 test backend
-- (schema-h2.sql) the same column types map to H2's JSON types and accept
-- plain string binding — verified probe, no per-backend SQL.
-- =============================================================================

CREATE TABLE IF NOT EXISTS tenant_common.document_metadata (
    id                  UUID PRIMARY KEY,
    tenant_id           UUID NOT NULL,
    firm_id             UUID NOT NULL,
    document_id         UUID NOT NULL,
    document_version    INTEGER NOT NULL DEFAULT 1,
    client_file_id      UUID,
    -- Provenance of the OCR occurrence that populated this row:
    ocr_event_id        VARCHAR(128),
    text_sha256         VARCHAR(64),
    status              VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    errors              TEXT,
    metadata            JSONB        NOT NULL DEFAULT '{}',
    provenance          JSONB        NOT NULL DEFAULT '{}',
    extracted_at        TIMESTAMPTZ,
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_dm_status CHECK (status IN ('PENDING','EXTRACTED','FAILED'))
);

-- One metadata row per document (per the owning tenant+firm); re-OCR refreshes
-- the same row. Including tenant_id in the key means even a row written by a
-- DIFFERENT tenant for the same document would violate the constraint — the
-- isolation holds even if the RLS layer were ever disabled.
CREATE UNIQUE INDEX IF NOT EXISTS idx_dm_doc
    ON tenant_common.document_metadata (tenant_id, document_id);
-- The drain path picks up PENDING rows (e.g. non-text MIME types waiting on a
-- real OCR pass) oldest-first.
CREATE INDEX IF NOT EXISTS idx_dm_pending
    ON tenant_common.document_metadata (status, updated_at);

-- ── RLS: same shape as the V1 jobs table (V9 core-app policies) ────────────
ALTER TABLE tenant_common.document_metadata ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_metadata FORCE ROW LEVEL SECURITY;

CREATE POLICY document_metadata_tenant_policy
    ON tenant_common.document_metadata AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants follow the V1 floor: DML for the runtime role, full for the migrator.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_metadata
    TO haawks_app, haawks_migrator;
