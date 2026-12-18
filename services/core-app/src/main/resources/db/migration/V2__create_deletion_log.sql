CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

CREATE TABLE IF NOT EXISTS tenant_common.deletion_log (
    id              UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    actor_user_id   UUID REFERENCES tenant_common.users(id),
    target_type     VARCHAR(100) NOT NULL,
    target_id       UUID NOT NULL,
    reason          TEXT,
    hash_chain      VARCHAR(64) NOT NULL,
    certificate_pem TEXT,
    verified        BOOLEAN DEFAULT FALSE,
    performed_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_deletion_log_firm ON tenant_common.deletion_log(firm_id);
CREATE INDEX IF NOT EXISTS idx_deletion_log_hash ON tenant_common.deletion_log(hash_chain);
