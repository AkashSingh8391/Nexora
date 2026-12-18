-- V4: hash-chain columns for the tamper-evident audit log.
-- Each tenant-scoped event carries `chain_seq`, `previous_hash` and
-- `event_hash` (SHA-256 over a canonical pre-image, see shared AuditHashing).
-- Any historical edit breaks the chain from that point.
--
-- Pre-tenant security events (e.g. OTP send/verify, before a firm exists)
-- cannot reference a tenant/firm, so those columns become NULLABLE; such
-- rows are self-sealed (event_hash with genesis previous_hash, no chain_seq)
-- and excluded from chain verification.
ALTER TABLE tenant_common.audit_events
    ALTER COLUMN tenant_id DROP NOT NULL,
    ALTER COLUMN firm_id   DROP NOT NULL,
    ADD COLUMN IF NOT EXISTS chain_seq     BIGINT,
    ADD COLUMN IF NOT EXISTS previous_hash VARCHAR(64),
    ADD COLUMN IF NOT EXISTS event_hash    VARCHAR(64);

-- One sequence position per tenant, ever.
CREATE UNIQUE INDEX IF NOT EXISTS idx_audit_tenant_seq
    ON tenant_common.audit_events (tenant_id, chain_seq)
    WHERE chain_seq IS NOT NULL;
