-- =============================================================================
-- V4 (capture-service): confidence evaluation + review queue — pipeline state
-- for the confidence/review task (§2–§5 of that task).
--
-- Two NEW tables; no existing table is altered:
--   1. document_confidence   — one row per (tenant, document), latest-wins:
--      the gate-based evaluation of the classification confidence, the client
--      matching confidence and the extracted-metadata/OCR quality, and the
--      resulting ProcessingDecision. A re-evaluation refreshes the SAME row
--      (§7 "Ensure idempotent processing", "duplicate events do not create
--      duplicate results").
--   2. document_review_queue — one open item per (tenant, document): a
--      non-AUTO decision lands here for staff verification (§4). Re-
--      processing an open (PENDING/IN_REVIEW) item refreshes its snapshot;
--      a decided item (APPROVED/CORRECTED/REJECTED) is never re-opened by
--      the pipeline (decisions are human, §5 "Recording review decisions").
--
-- Review DECISIONS are additionally sealed into the shared tamper-evident
-- audit chain (tenant_common.audit_events, written with shared AuditHashing
-- exactly as core-app / identity-service do) — that is the audit history
-- (§5.9 "Maintaining an audit history"); the queue row stores the CURRENT
-- decision, the chain stores the ordered history.
--
-- Isolation: both tables carry tenant_id + firm_id and get the V9-shaped
-- RLS (ENABLE + FORCE, tenant policy keyed on the app.current_tenant GUC)
-- plus the same grants floor as V1–V3.
--
-- These are NEW pipeline/review states. The V28 document-lifecycle
-- statuses on files.status are untouched (§9).
-- =============================================================================

-- ── 1. document_confidence ──────────────────────────────────────────────────

CREATE TABLE IF NOT EXISTS tenant_common.document_confidence (
    id                          UUID PRIMARY KEY,
    tenant_id                   UUID NOT NULL,
    firm_id                     UUID NOT NULL,
    document_id                 UUID NOT NULL,
    -- The classified occurrence this evaluation was produced for (provenance).
    ocr_event_id                VARCHAR(128),
    -- The decision (§3). Not a V28 lifecycle status.
    decision                    VARCHAR(20) NOT NULL,
    -- The two independent confidence scores (§2 "keep them separate").
    classification_confidence   NUMERIC(4,2),
    matching_confidence         NUMERIC(4,2),
    -- The full structured result + the stored decision reasons (§2/§6 "a
    -- transparent and explainable evaluation strategy").
    result                      JSONB NOT NULL DEFAULT '{}',
    processed_at                TIMESTAMPTZ,
    updated_at                  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_dcf_decision CHECK (decision IN
        ('AUTO_PROCESS','REVIEW_REQUIRED','UNMATCHED','AMBIGUOUS','PROCESSING_FAILED'))
);

-- One confidence row per document in the owning tenant+firm (tenant in the
-- key = isolation even if RLS were disabled, mirrors V2/V3).
CREATE UNIQUE INDEX IF NOT EXISTS idx_dcf_tenant_doc
    ON tenant_common.document_confidence (tenant_id, document_id);

-- Drain by decision (the queue pull for the non-AUTO decisions).
CREATE INDEX IF NOT EXISTS idx_dcf_decision
    ON tenant_common.document_confidence (decision, updated_at);

-- ── 2. document_review_queue ───────────────────────────────────────────────

CREATE TABLE IF NOT EXISTS tenant_common.document_review_queue (
    id                          UUID PRIMARY KEY,
    tenant_id                   UUID NOT NULL,
    firm_id                     UUID NOT NULL,
    document_id                 UUID NOT NULL,
    -- §4 queue content:
    original_filename           VARCHAR(500),
    document_type               VARCHAR(50),
    category                    VARCHAR(40),
    -- Extracted metadata snapshot (the document_metadata.result JSONB).
    metadata                    JSONB NOT NULL DEFAULT '{}',
    classification_confidence   NUMERIC(4,2),
    client_matching_confidence  NUMERIC(4,2),
    suggested_client_id         UUID,
    review_reason               TEXT,
    -- The processing timestamp the item was enqueued (and re-processed).
    enqueued_at                 TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- §4 review states (proposed workflow states, not V28 lifecycle).
    status                      VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    -- §5 review-decision fields:
    assigned_client_id          UUID,
    assigned_document_type      VARCHAR(50),
    assigned_category           VARCHAR(40),
    reviewer_user_id            UUID,
    review_notes                TEXT,
    reviewed_at                 TIMESTAMPTZ,
    updated_at                  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_drq_status CHECK (status IN
        ('PENDING','IN_REVIEW','APPROVED','CORRECTED','REJECTED'))
);

-- One queue item per document in the owning tenant+firm: duplicate pipeline
-- events upsert the SAME row (§7 idempotency) instead of piling up.
CREATE UNIQUE INDEX IF NOT EXISTS idx_drq_tenant_doc
    ON tenant_common.document_review_queue (tenant_id, document_id);

-- Staff worklist: pending items oldest-first within the acting firm.
CREATE INDEX IF NOT EXISTS idx_drq_worklist
    ON tenant_common.document_review_queue (status, firm_id, enqueued_at);

-- ── RLS: same shape as V1–V3 (V9 core-app policies) ────────────────────────

ALTER TABLE tenant_common.document_confidence ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_confidence FORCE ROW LEVEL SECURITY;

CREATE POLICY document_confidence_tenant_policy
    ON tenant_common.document_confidence AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

ALTER TABLE tenant_common.document_review_queue ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_review_queue FORCE ROW LEVEL SECURITY;

CREATE POLICY document_review_queue_tenant_policy
    ON tenant_common.document_review_queue AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants: DML for the runtime role, full for the migrator (V1–V3 floor).
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_confidence
    TO nexora_app, nexora_migrator;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.document_review_queue
    TO nexora_app, nexora_migrator;
