-- Week 4: explicit financial-year/category semantics on the existing folder tree.
-- The folder tree remains the source of truth for navigation and files.folder_id.
ALTER TABLE tenant_common.folders
    ADD COLUMN IF NOT EXISTS folder_kind VARCHAR(24) NOT NULL DEFAULT 'CUSTOM',
    ADD COLUMN IF NOT EXISTS financial_year_start SMALLINT,
    ADD COLUMN IF NOT EXISTS category_key VARCHAR(64);

CREATE TABLE IF NOT EXISTS tenant_common.document_categories (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    category_key VARCHAR(64) NOT NULL,
    display_name VARCHAR(120) NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (tenant_id, firm_id, category_key)
);
ALTER TABLE tenant_common.document_categories ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.document_categories FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS document_categories_tenant_policy ON tenant_common.document_categories;
CREATE POLICY document_categories_tenant_policy ON tenant_common.document_categories
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

INSERT INTO tenant_common.document_categories (id, tenant_id, firm_id, category_key, display_name, sort_order)
SELECT gen_random_uuid(), t.id, f.id, c.category_key, c.display_name, c.sort_order
FROM public.tenants t
JOIN tenant_common.firms f ON f.tenant_id = t.id
CROSS JOIN (VALUES
  ('IDENTITY_AML','Identity & AML',10),
  ('ENGAGEMENT_LETTERS','Engagement Letters',20),
  ('SOURCE_FINANCIAL_RECORDS','Source Financial Records',30),
  ('COMPLIANCE_OUTPUTS','Compliance Outputs',40),
  ('FILING_EVIDENCE','Filing Evidence',50),
  ('CLIENT_APPROVALS_SIGNATURES','Client Approvals & Signatures',60),
  ('WORKING_PAPERS','Working Papers',70),
  ('ADVICE_CORRESPONDENCE','Advice & Correspondence',80),
  ('INTERNAL_FIRM_RECORDS','Internal Firm Records',90)
) AS c(category_key, display_name, sort_order)
ON CONFLICT (tenant_id, firm_id, category_key) DO NOTHING;

CREATE INDEX IF NOT EXISTS idx_folders_client_year
    ON tenant_common.folders(tenant_id, client_file_id, financial_year_start)
    WHERE folder_kind = 'FINANCIAL_YEAR' AND deleted_at IS NULL;
CREATE UNIQUE INDEX IF NOT EXISTS idx_folders_one_financial_year
    ON tenant_common.folders(tenant_id, client_file_id, financial_year_start)
    WHERE folder_kind = 'FINANCIAL_YEAR' AND deleted_at IS NULL;
