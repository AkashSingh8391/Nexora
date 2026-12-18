-- invitation_tokens: secure, single-use tokens for self-service invitation acceptance.
--
-- Lifecycle:
--   PENDING  → ACCEPTED (used) or EXPIRED (past expires_at) or REVOKED (admin)
--
-- Security model:
--   - token_hash: SHA-256 of the random token (never store plaintext)
--   - token is sent once in the invitation email; the client submits it back
--   - single-use: accepted_at is set on first successful validation
--   - expiry: configurable via INVITATION_TOKEN_TTL_HOURS (default 168h / 7 days)
--
-- RLS: the insert/select/update flows go through the existing tenant-aware
-- connection, so the V9 RLS policies scope all operations to the acting tenant.

CREATE TABLE IF NOT EXISTS tenant_common.invitation_tokens (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       UUID NOT NULL,
    user_id         UUID NOT NULL REFERENCES tenant_common.users(id) ON DELETE CASCADE,
    token_hash      VARCHAR(64) NOT NULL,                    -- SHA-256 hex
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING',   -- PENDING | ACCEPTED | EXPIRED | REVOKED
    expires_at      TIMESTAMPTZ NOT NULL,
    accepted_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Unique index: one PENDING token per user (no volatile functions in predicate).
-- Expiry is enforced at the application layer (checked on every read).
CREATE UNIQUE INDEX IF NOT EXISTS uq_invitation_token_active_user
    ON tenant_common.invitation_tokens (user_id)
    WHERE status = 'PENDING';

-- Token lookup index.
CREATE INDEX IF NOT EXISTS idx_invitation_token_hash
    ON tenant_common.invitation_tokens (token_hash);

-- Tenant isolation index.
CREATE INDEX IF NOT EXISTS idx_invitation_token_tenant
    ON tenant_common.invitation_tokens (tenant_id);

-- Auto-update updated_at.
CREATE OR REPLACE FUNCTION tenant_common.touch_invitation_tokens()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_touch_invitation_tokens ON tenant_common.invitation_tokens;
CREATE TRIGGER trg_touch_invitation_tokens
    BEFORE UPDATE ON tenant_common.invitation_tokens
    FOR EACH ROW EXECUTE FUNCTION tenant_common.touch_invitation_tokens();
