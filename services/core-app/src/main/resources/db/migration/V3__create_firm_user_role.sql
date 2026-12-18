-- V3: Firm, User, Role, user_roles with RLS policies

CREATE TABLE IF NOT EXISTS tenant_common.firms (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES tenant_common.tenants(id) ON DELETE CASCADE,
    name          VARCHAR(255) NOT NULL,
    company_number VARCHAR(50),
    city          VARCHAR(100),
    postcode      VARCHAR(20),
    country       VARCHAR(2) NOT NULL DEFAULT 'GB',
    email         VARCHAR(255),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at    TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS tenant_common.users (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES tenant_common.tenants(id) ON DELETE CASCADE,
    firm_id       UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    email         VARCHAR(255) NOT NULL,
    email_verified BOOLEAN NOT NULL DEFAULT FALSE,
    password_hash VARCHAR(255),
    first_name    VARCHAR(100),
    last_name     VARCHAR(100),
    role_id       UUID,
    status        VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    last_login_at TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at    TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS tenant_common.roles (
    id            UUID PRIMARY KEY,
    firm_id       UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    name          VARCHAR(100) NOT NULL,
    description   VARCHAR(255),
    permissions   JSONB NOT NULL DEFAULT '[]'::jsonb,
    is_system     BOOLEAN NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS tenant_common.user_roles (
    user_id UUID REFERENCES tenant_common.users(id) ON DELETE CASCADE,
    role_id UUID REFERENCES tenant_common.roles(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, role_id)
);

-- RLS: firm row belongs to its tenant. Policy names are fixed, so guard with
-- DROP-IF-EXISTS to stay idempotent on a re-run against the live shared DB.
ALTER TABLE tenant_common.firms ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS firm_tenant_isolation ON tenant_common.firms;
CREATE POLICY firm_tenant_isolation ON tenant_common.firms
    USING (tenant_id = current_setting('app.current_tenant')::uuid);

ALTER TABLE tenant_common.users ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS user_tenant_isolation ON tenant_common.users;
CREATE POLICY user_tenant_isolation ON tenant_common.users
    USING (tenant_id = current_setting('app.current_tenant')::uuid);
