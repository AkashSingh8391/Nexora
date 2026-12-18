-- V21: Client entity + object-level access via client_files.
--
-- Renames the legacy `client_parties` table to `clients`, migrates its
-- data into the new shape (type→client_type, single email→emails array),
-- rewires the FKs that pointed at client_parties (client_files.client_id,
-- work_groups.client_id), and completes the client_files tenant policy
-- (added WITH CHECK so DML also enforces the gate — the V9 version
-- matched on USING only).
--
-- client_parties is NOT dropped: EvidenceExportService still queries it,
-- so it stays as a read-only legacy mirror in parallel. All new writes go
-- to clients.

-- 1. Create new `clients` table (properly named, new shape)
CREATE TABLE IF NOT EXISTS tenant_common.clients (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    name            VARCHAR(255) NOT NULL,
    client_type     VARCHAR(50) NOT NULL DEFAULT 'LIMITED_COMPANY',
    emails          TEXT[] NOT NULL DEFAULT '{}',
    phone           VARCHAR(30),
    address_line1   VARCHAR(255),
    city            VARCHAR(100),
    postcode        VARCHAR(20),
    country         VARCHAR(2) DEFAULT 'GB',
    notes           TEXT,
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    metadata        JSONB DEFAULT '{}'::jsonb,
    created_by      UUID REFERENCES tenant_common.users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_clients_firm ON tenant_common.clients(firm_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_clients_firm_name
    ON tenant_common.clients(firm_id, name) WHERE deleted_at IS NULL;

-- 2. RLS. V9 force-enables RLS on every tenant_common table and runs a
--    bulk GRANT for ALL TABLES IN SCHEMA (owner → public), which covers
--    this table; the explicit ENABLE below only documents intent. Policy
--    style matches V3/V8 (uuid cast) — identical behaviour to V9's
--    ::text style for the GUC values that occur in practice.
ALTER TABLE tenant_common.clients ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS client_tenant_isolation ON tenant_common.clients;
CREATE POLICY client_tenant_isolation ON tenant_common.clients
    USING (tenant_id = current_setting('app.current_tenant')::uuid)
    WITH CHECK (tenant_id = current_setting('app.current_tenant')::uuid);

-- 3. Migrate legacy client_parties → clients (one-time, idempotent).
--    client_parties keeps ALL its legacy rows (including deleted_at IS NOT
--    NULL) because EvidenceExportService still reads it; we only mirror
--    the live rows into the new table.
INSERT INTO tenant_common.clients
    (id, tenant_id, firm_id, name, client_type, emails, phone,
     address_line1, city, postcode, country, notes, status, metadata,
     created_at, updated_at)
SELECT
    id, tenant_id, firm_id, name,
    COALESCE(NULLIF(type, ''), 'LIMITED_COMPANY'),
    CASE WHEN email IS NULL OR email = '' THEN '{}'::text[] ELSE ARRAY[email] END,
    phone, address_line1, city, postcode, country, notes, status, metadata,
    created_at, updated_at
FROM tenant_common.client_parties
WHERE deleted_at IS NULL
ON CONFLICT (id) DO NOTHING;

-- 4. Rewire the FKs that pointed at client_parties so the new `clients`
--    table is referenced (client_files.client_id, work_groups.client_id).
ALTER TABLE tenant_common.client_files
    DROP CONSTRAINT client_files_client_id_fkey;
ALTER TABLE tenant_common.client_files
    ADD CONSTRAINT client_files_client_id_fkey
        FOREIGN KEY (client_id) REFERENCES tenant_common.clients(id);

ALTER TABLE tenant_common.work_groups
    DROP CONSTRAINT work_groups_client_id_fkey;
ALTER TABLE tenant_common.work_groups
    ADD CONSTRAINT work_groups_client_id_fkey
        FOREIGN KEY (client_id) REFERENCES tenant_common.clients(id);

-- 5. Repoint the client_files tenant policy at the new table. V9's policy
--    sub-queried client_parties, so any client id that exists only in
--    clients (i.e. every client created via the new API) would fail the
--    EXISTS gate and the app role could not insert its auto client file.
--    All live legacy rows were mirrored into clients in step 3 under the
--    SAME ids, and the FK (step 4) now points at clients — so gating on
--    clients is exact. WITH CHECK is written explicitly (it defaults to
--    USING in Postgres) for clarity.
DROP POLICY IF EXISTS client_files_tenant_policy ON tenant_common.client_files;
CREATE POLICY client_files_tenant_policy ON tenant_common.client_files AS PERMISSIVE FOR ALL
USING (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND EXISTS (
        SELECT 1 FROM tenant_common.clients c
        WHERE c.id = client_files.client_id
          AND c.tenant_id = client_files.tenant_id
          AND c.firm_id = client_files.firm_id
    )
)
WITH CHECK (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND EXISTS (
        SELECT 1 FROM tenant_common.clients c
        WHERE c.id = client_files.client_id
          AND c.tenant_id = client_files.tenant_id
          AND c.firm_id = client_files.firm_id
    )
);
