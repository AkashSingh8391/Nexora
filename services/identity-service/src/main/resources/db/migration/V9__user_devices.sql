-- V9: user_devices — device review / session control (§7: "review active
-- devices, end sessions and set an auto-lock timer").
--
-- Convergence rule (same as V4/V5 + V6/V7): both services share one Postgres
-- DB but keep separate flyway history tables. core-app's V8 also creates this
-- table, so every statement here is idempotent (IF NOT EXISTS / ON CONFLICT)
-- and the schema converges no matter which service boots first.
-- Identity maps the entity (JPA ddl-auto=validate), so it needs its own
-- migration that guarantees the DDL.
CREATE TABLE IF NOT EXISTS tenant_common.user_devices (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    user_id         UUID NOT NULL REFERENCES tenant_common.users(id) ON DELETE CASCADE,
    device_name     VARCHAR(255) NOT NULL,
    device_type     VARCHAR(50) NOT NULL DEFAULT 'browser',
    last_used_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_user_devices_user ON tenant_common.user_devices(user_id);
CREATE INDEX IF NOT EXISTS idx_user_devices_firm ON tenant_common.user_devices(firm_id);

ALTER TABLE tenant_common.user_devices ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS user_device_tenant_isolation ON tenant_common.user_devices;
CREATE POLICY user_device_tenant_isolation ON tenant_common.user_devices
    USING (tenant_id = current_setting('app.current_tenant')::uuid);
