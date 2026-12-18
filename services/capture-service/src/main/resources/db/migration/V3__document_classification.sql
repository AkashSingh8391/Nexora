-- =============================================================================
-- V3 (capture-service): document_classification — the combined classification +
-- client-matching result for one document (§5–§7 of the classification/matching
-- task).
--
-- One row per (tenant, document), LATEST-wins on re-processing (re-OCR or a
-- re-run): a replayed / re-classified document refreshes the SAME row
-- (`updated_at` bumps) instead of creating a duplicate (§7 "Duplicate events
-- do not create duplicate results"; "Processing is idempotent").
--
-- `result` is the full structured output (JSONB in Postgres; TEXT on the H2
-- test backend — the store binds/reads it as a plain string on both, verified).
-- The headline fields (category, document type, matching status, matched
-- client) are also stored in columns so the later review-queue / filing /
-- search stages can query them without parsing the JSONB.
--
-- This table is NEW pipeline state. It does NOT touch the V28 document-
-- lifecycle statuses on `files` (§9), and it never writes to
-- `tenant_common.clients` — matching READS clients only (§3 "Do not create /
-- modify client records").
-- =============================================================================

CREATE TABLE IF NOT EXISTS tenant_common.document_classification (
    id                   UUID PRIMARY KEY,
    tenant_id            UUID NOT NULL,
    firm_id              UUID NOT NULL,
    document_id          UUID NOT NULL,
    -- The OCR occurrence this result was produced for (provenance + idempotency).
    ocr_event_id         VARCHAR(128),
    -- Classification half (§5).
    document_type        VARCHAR(50),
    category             VARCHAR(40),
    classification_status VARCHAR(20) NOT NULL,
    classification_confidence NUMERIC(4,2),
    -- Client-matching half (§5).
    matching_status      VARCHAR(20) NOT NULL,
    matched_client_id    UUID,
    matching_confidence  NUMERIC(4,2),
    -- Full structured result + the stored decision reasons (§6).
    result               JSONB        NOT NULL DEFAULT '{}',
    -- A short excerpt of the text classification actually scanned (§10 keeps
    -- it bounded): evidence for the review stage + a test-observable audit
    -- of WHICH text produced the decision. NOT the full document.
    document_excerpt     TEXT,
    errors               TEXT,
    processed_at         TIMESTAMPTZ,
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_dcl_class_status CHECK (classification_status IN ('CLASSIFIED','UNCLASSIFIED')),
    CONSTRAINT chk_dcl_match_status CHECK (matching_status IN ('MATCHED','UNMATCHED','AMBIGUOUS','REVIEW_REQUIRED'))
);

-- One classification row per document in the owning tenant+firm. Including
-- tenant_id in the key means a row written by a DIFFERENT tenant for the
-- same document violates the constraint — isolation holds even if RLS were
-- ever disabled (mirrors V2).
CREATE UNIQUE INDEX IF NOT EXISTS idx_dcl_tenant_doc
    ON tenant_common.document_classification (tenant_id, document_id);

-- The review queue (§5) will pull UNMATCHED / AMBIGUOUS / REVIEW_REQUIRED
-- rows; a drain index oldest-first.
CREATE INDEX IF NOT EXISTS idx_dcl_review
    ON tenant_common.document_classification (matching_status, updated_at);

-- ── RLS: same shape as the V1/V2 tables (V9 core-app policies) ─────────────
ALTER TABLE tenant_common.document_classification ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_classification FORCE ROW LEVEL SECURITY;

CREATE POLICY document_classification_tenant_policy
    ON tenant_common.document_classification AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants follow the V1/V2 floor: DML for the runtime role, full for the migrator.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_classification
    TO haawks_app, haawks_migrator;
