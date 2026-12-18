-- V5: core-app side of the tamper-evident audit chain.
-- Same table + history as identity-service (shared Postgres), so this mirrors
-- identity's V4 to converge the schema no matter which service boots first:
--   - tenant_id/firm_id made nullable (pre-tenant security events, e.g. OTP,
--     self-seal with a genesis hash but no chain_seq)
--   - chain_seq / previous_hash / event_hash chain columns
--   - the per-tenant sequence index + an action index for audit reads
-- All statements are idempotent (IF NOT EXISTS / already-applied no-ops).
ALTER TABLE tenant_common.audit_events
    ALTER COLUMN tenant_id DROP NOT NULL,
    ALTER COLUMN firm_id   DROP NOT NULL,
    ADD COLUMN IF NOT EXISTS chain_seq     BIGINT,
    ADD COLUMN IF NOT EXISTS previous_hash VARCHAR(64),
    ADD COLUMN IF NOT EXISTS event_hash    VARCHAR(64);

CREATE UNIQUE INDEX IF NOT EXISTS idx_audit_tenant_seq
    ON tenant_common.audit_events (tenant_id, chain_seq)
    WHERE chain_seq IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_audit_action ON tenant_common.audit_events (action);
