-- =============================================================================
-- V4 (capture-service): text extraction results — one row per (event) job.
--
-- The hybrid OCR worker (§Sprint-4 OCR) persists the structured extraction
-- result here so it is retrievable for verification and later integration
-- (search, preview text overlays, …) WITHOUT re-running OCR (idempotency:
-- a re-delivered job that already has a result is not re-extracted).
--
-- Data-residency / confidentiality (§6): the extracted text is stored in
-- this tenant-scoped table (same RLS posture as V1) — never sent to an
-- external OCR API. `pages` carries the per-page breakdown (JSON array);
-- `combined` carries the concatenation for whole-document consumers.
--
-- Shared-database rules (HDC-ARCH-002 §15): per-row tenant ownership,
-- ENABLE + FORCE RLS keyed on the session GUC `app.current_tenant`
-- (an empty GUC matches zero rows — fail closed).
-- =============================================================================

CREATE TABLE IF NOT EXISTS tenant_common.extraction_results (
    id                 UUID PRIMARY KEY,
    event_id           VARCHAR(128) NOT NULL,
    tenant_id          UUID NOT NULL,
    firm_id            UUID NOT NULL,
    document_id        UUID NOT NULL,
    status             VARCHAR(20) NOT NULL,           -- SUCCESS | PARTIAL | FAILED
    file_type          VARCHAR(20),
    total_pages        INTEGER,
    failed_pages       INTEGER NOT NULL DEFAULT 0,
    fallback_pages     INTEGER NOT NULL DEFAULT 0,
    avg_confidence     DOUBLE PRECISION,
    pages              JSONB,                           -- [{page, method, confidence, fallbackUsed, error, text}]
    combined           TEXT,
    method_counts      JSONB,                           -- {"TESSERACT": 12, "NATIVE_PDF": 88, ...}
    elapsed_ms         BIGINT,
    last_error         TEXT,
    extracted_at       TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- One extraction per job occurrence (idempotency: the worker checks
-- existsForEvent() before spawning OCR; the index makes that cheap).
CREATE UNIQUE INDEX IF NOT EXISTS idx_extraction_event
    ON tenant_common.extraction_results (tenant_id, event_id);

-- Per-document lookups (the "make extracted text accessible" consumer).
CREATE INDEX IF NOT EXISTS idx_extraction_document
    ON tenant_common.extraction_results (document_id, extracted_at);

ALTER TABLE tenant_common.extraction_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.extraction_results FORCE ROW LEVEL SECURITY;

CREATE POLICY extraction_results_tenant_policy
    ON tenant_common.extraction_results AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.extraction_results
    TO haawks_app, haawks_migrator;
