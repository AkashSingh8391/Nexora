-- =============================================================================
-- V6 (capture-service): staff correction + automatic filing — pipeline state
-- for the correction/approval/filing task (§10–§14 of that task).
--
-- Two NEW tables; no existing table is altered:
--
--   1. document_corrections — an APPEND-ONLY versioned log of staff metadata
--      corrections. The extractor's result (tenant_common.document_metadata)
--      is NEVER overwritten: the original OCR/extracted value stays the
--      source of record, and every correction is its own row carrying
--      original_value + corrected_value + field name + staff id + timestamp
--      + reason (§2 "Store corrections separately and versioned",
--      "do not overwrite the original OCR extraction"). Downstream stages
--      read the LATEST version per (document, field); the log itself is
--      immutable (no UPDATE/DELETE by the pipeline).
--
--   2. document_filing — one filing record per (tenant, document): the
--      CURRENT placement state (PENDING → FILIED / FAILED / EXCEPTION,
--      FILING while in flight) plus the full provenance (§6): original
--      filename, original storage ref, final folder, category/type,
--      financial year, capture + filing timestamps, filing method
--      (AUTO / STAFF_ASSISTED / MANUAL_RETRY), approver/reviewer. UNIQUE
--      (tenant_id, document_id) makes a re-triggered filing an idempotent
--      refresh of the SAME row (§7 "no duplicate records on retry"), and a
--      FILIED record is never re-moved.
--
-- Approval/rejection/correction/filing DECISIONS are additionally sealed
-- into the shared tamper-evident audit chain (tenant_common.audit_events,
-- written with shared AuditHashing exactly as core-app / identity-service
-- do) — that is the filing audit history (§14); the filing row stores the
-- CURRENT placement, the chain stores the ordered history.
--
-- Isolation: both tables carry tenant_id + firm_id and get the V5-shaped
-- RLS (ENABLE + FORCE, tenant policy keyed on the app.current_tenant GUC)
-- plus the same grants floor as V1–V5.
--
-- These are NEW pipeline states. The V28 document-lifecycle statuses on
-- files.status are untouched (§9/§14).
-- =============================================================================

-- ── 1. document_corrections (append-only, versioned) ───────────────────────

CREATE TABLE IF NOT EXISTS tenant_common.document_corrections (
    id                          UUID PRIMARY KEY,
    tenant_id                   UUID NOT NULL,
    firm_id                     UUID NOT NULL,
    document_id                 UUID NOT NULL,
    -- The corrected field: a `document_metadata` JSON key
    -- (companyName, documentDate, financialYear, …). Classification /
    -- client corrections live on the review-queue row (V5) — they are
    -- decided once per review, not versioned field-by-field.
    field                       VARCHAR(64) NOT NULL,
    -- The extractor's value at correction time (null when the field was
    -- absent — a correction can add a missing value, it can never fabricate
    -- one: the service validates against the source document's snapshot).
    original_value              TEXT,
    -- The staff-supplied value (validated, never empty).
    corrected_value             TEXT NOT NULL,
    corrected_by                UUID NOT NULL,
    reason                      TEXT,
    -- Monotonic per (document, field): 1, 2, 3 …
    version                     INTEGER NOT NULL,
    corrected_at                TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_correction_version CHECK (version >= 1)
);

-- The version sequence: one append per (document, field, version). Re-
-- correcting the same field is a NEW row (version+1), never an UPDATE.
CREATE UNIQUE INDEX IF NOT EXISTS idx_corrections_doc_field_version
    ON tenant_common.document_corrections (tenant_id, document_id, field, version);

-- Latest-value read for a field (filing resolves financial year here first).
CREATE INDEX IF NOT EXISTS idx_corrections_doc_field
    ON tenant_common.document_corrections (tenant_id, document_id, field, version DESC);

-- ── 2. document_filing (one record per document) ───────────────────────────

CREATE TABLE IF NOT EXISTS tenant_common.document_filing (
    id                          UUID PRIMARY KEY,
    tenant_id                   UUID NOT NULL,
    firm_id                     UUID NOT NULL,
    document_id                 UUID NOT NULL,
    -- §13 destination: the APPROVED/CORRECTED assignment (review queue),
    -- validated against the firm's live clients at filing time.
    client_id                   UUID,
    client_file_id              UUID,
    -- §6/§13 final placement: the category subfolder the document sits in.
    final_folder_id             UUID,
    final_folder_path           TEXT,
    document_type               VARCHAR(50),
    category                    VARCHAR(40),
    -- §12 step 3: the resolved financial / tax year (template folder name).
    financial_year              VARCHAR(32),
    -- §12/§6: how the filing happened (never by upload source).
    method                      VARCHAR(20) NOT NULL DEFAULT 'STAFF_ASSISTED',
    -- §6 provenance (the approval + reviewer info the record must carry).
    approved_by                 UUID,
    filed_by                    UUID,
    original_filename           VARCHAR(500),
    original_storage_key        VARCHAR(500),
    captured_at                 TIMESTAMPTZ,
    filed_at                    TIMESTAMPTZ,
    -- §12/§13 state (NEW pipeline states, not V28 lifecycle):
    --   PENDING   — approved, not yet filed (auto-file off or not triggered)
    --   FILING    — a filing attempt is in flight
    --   FILIED    — placed; re-filing is a no-op (idempotent)
    --   FAILED    — last attempt failed; last_error carries the reason;
    --               safe retry via trigger/retry API (§13 "safe retry")
    --   EXCEPTION — destination undeterminable (e.g. no financial year):
    --               not guessed (§12 "if the destination cannot be
    --               determined, do not guess — return it to exception");
    --               a correction can supply the missing input, then retry
    status                      VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    last_error                  TEXT,
    attempts                    INTEGER NOT NULL DEFAULT 0,
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at                  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_filing_status CHECK (status IN
        ('PENDING','FILING','FILIED','FAILED','EXCEPTION')),
    CONSTRAINT chk_filing_method CHECK (method IN
        ('AUTO','STAFF_ASSISTED','MANUAL_RETRY'))
);

-- One filing record per document in the owning tenant+firm: a re-triggered
-- filing refreshes the SAME row (§7 "no duplicate records on retry",
-- "multiple filing records per document/destination" stays in the audit
-- chain, not here).
CREATE UNIQUE INDEX IF NOT EXISTS idx_filing_tenant_doc
    ON tenant_common.document_filing (tenant_id, document_id);

-- Drain by state (retry sweeps pull FAILED / EXCEPTION rows).
CREATE INDEX IF NOT EXISTS idx_filing_status
    ON tenant_common.document_filing (status, firm_id, updated_at);

-- ── RLS: same shape as V5 (V9 core-app policies) ───────────────────────────

ALTER TABLE tenant_common.document_corrections ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_corrections FORCE ROW LEVEL SECURITY;

CREATE POLICY document_corrections_tenant_policy
    ON tenant_common.document_corrections AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

ALTER TABLE tenant_common.document_filing ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_filing FORCE ROW LEVEL SECURITY;

CREATE POLICY document_filing_tenant_policy
    ON tenant_common.document_filing AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants: DML for the runtime role, full for the migrator (V1–V5 floor).
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_corrections
    TO haawks_app, haawks_migrator;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_filing
    TO haawks_app, haawks_migrator;
