-- UUID extension is already active; uuid_generate_v4() is not used because
-- the application generates UUIDs in Java/Kotlin before INSERT.

CREATE SCHEMA IF NOT EXISTS tenant_common;

-- Top-level tenant registry (one row per customer account)
CREATE TABLE IF NOT EXISTS public.tenants (
    id              UUID PRIMARY KEY,
    schema_name     VARCHAR(100) NOT NULL UNIQUE,
    firm_name       VARCHAR(255) NOT NULL,
    plan_tier       VARCHAR(50) NOT NULL DEFAULT 'STARTER',
    practice_status VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    created_by      UUID,
    firm_number     VARCHAR(50),
    settings        JSONB DEFAULT '{}'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE SCHEMA IF NOT EXISTS tenant_common;

CREATE TABLE IF NOT EXISTS tenant_common.firms (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    name            VARCHAR(255) NOT NULL,
    company_number  VARCHAR(50),
    city            VARCHAR(100),
    postcode        VARCHAR(20),
    country         VARCHAR(2) DEFAULT 'GB',
    email           VARCHAR(255),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_firms_tenant ON tenant_common.firms(tenant_id);

CREATE TABLE IF NOT EXISTS tenant_common.roles (
    id              UUID PRIMARY KEY,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    name            VARCHAR(100) NOT NULL,
    description     TEXT,
    permissions     JSONB DEFAULT '[]'::jsonb,
    is_system       BOOLEAN DEFAULT FALSE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_roles_firm_name ON tenant_common.roles(firm_id, name);

CREATE TABLE IF NOT EXISTS tenant_common.users (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    email           VARCHAR(255) NOT NULL,
    email_verified  BOOLEAN DEFAULT FALSE,
    password_hash   VARCHAR(255),
    first_name      VARCHAR(100),
    last_name       VARCHAR(100),
    role_id         UUID REFERENCES tenant_common.roles(id),
    status          VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    last_login_at   TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ,
    mfa_secret      VARCHAR(255),
    mfa_enabled     BOOLEAN DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_users_tenant_email ON tenant_common.users(tenant_id, email) WHERE deleted_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_users_firm ON tenant_common.users(firm_id);

CREATE TABLE IF NOT EXISTS tenant_common.sessions (
    id              UUID PRIMARY KEY,
    user_id         UUID NOT NULL REFERENCES tenant_common.users(id),
    token_hash      VARCHAR(255) NOT NULL,
    ip_address      VARCHAR(45),
    user_agent      TEXT,
    expires_at      TIMESTAMPTZ NOT NULL,
    revoked_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_sessions_user ON tenant_common.sessions(user_id);
CREATE INDEX IF NOT EXISTS idx_sessions_token ON tenant_common.sessions(token_hash);

CREATE TABLE IF NOT EXISTS tenant_common.audit_events (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    actor_user_id   UUID REFERENCES tenant_common.users(id),
    actor_type      VARCHAR(50) NOT NULL,
    action          VARCHAR(100) NOT NULL,
    resource_type   VARCHAR(100) NOT NULL,
    resource_id     UUID,
    ip_address      VARCHAR(45),
    user_agent      TEXT,
    details         JSONB DEFAULT '{}'::jsonb,
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_audit_tenant ON tenant_common.audit_events(tenant_id);
CREATE INDEX IF NOT EXISTS idx_audit_occurred ON tenant_common.audit_events(occurred_at);

CREATE TABLE IF NOT EXISTS tenant_common.client_parties (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    name            VARCHAR(255) NOT NULL,
    type            VARCHAR(50) NOT NULL DEFAULT 'INDIVIDUAL',
    email           VARCHAR(255),
    phone           VARCHAR(30),
    address_line1   VARCHAR(255),
    city            VARCHAR(100),
    postcode        VARCHAR(20),
    country         VARCHAR(2) DEFAULT 'GB',
    utr             VARCHAR(20),
    crn             VARCHAR(20),
    notes           TEXT,
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    metadata        JSONB DEFAULT '{}'::jsonb,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_client_parties_firm ON tenant_common.client_parties(firm_id);

CREATE TABLE IF NOT EXISTS tenant_common.client_files (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    client_id       UUID NOT NULL REFERENCES tenant_common.client_parties(id),
    matter_ref      VARCHAR(100),
    name            VARCHAR(500) NOT NULL,
    description     TEXT,
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    classification  VARCHAR(100),
    tags            TEXT[] DEFAULT '{}',
    created_by      UUID REFERENCES tenant_common.users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_client_files_client ON tenant_common.client_files(client_id);
CREATE INDEX IF NOT EXISTS idx_client_files_firm ON tenant_common.client_files(firm_id);

CREATE TABLE IF NOT EXISTS tenant_common.folders (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    client_file_id  UUID REFERENCES tenant_common.client_files(id),
    name            VARCHAR(255) NOT NULL,
    parent_id       UUID REFERENCES tenant_common.folders(id),
    path            TEXT NOT NULL,
    sort_order      INTEGER DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_folders_path ON tenant_common.folders(tenant_id, client_file_id, path) WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS tenant_common.files (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    client_file_id  UUID NOT NULL REFERENCES tenant_common.client_files(id),
    folder_id       UUID REFERENCES tenant_common.folders(id),
    filename        VARCHAR(500) NOT NULL,
    original_name   VARCHAR(500) NOT NULL,
    mime_type       VARCHAR(100),
    size_bytes      BIGINT,
    sha256          VARCHAR(64),
    storage_key     VARCHAR(500) NOT NULL,
    storage_backend VARCHAR(50) DEFAULT 'minio',
    version         INTEGER NOT NULL DEFAULT 1,
    is_latest       BOOLEAN DEFAULT TRUE,
    uploaded_by     UUID REFERENCES tenant_common.users(id),
    uploaded_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ,
    metadata        JSONB DEFAULT '{}'::jsonb
);
CREATE INDEX IF NOT EXISTS idx_files_client_file ON tenant_common.files(client_file_id);
CREATE INDEX IF NOT EXISTS idx_files_sha256 ON tenant_common.files(sha256) WHERE sha256 IS NOT NULL;

CREATE TABLE IF NOT EXISTS tenant_common.file_versions (
    id              UUID PRIMARY KEY,
    file_id         UUID NOT NULL REFERENCES tenant_common.files(id),
    version         INTEGER NOT NULL,
    filename        VARCHAR(500) NOT NULL,
    storage_key     VARCHAR(500) NOT NULL,
    size_bytes      BIGINT,
    sha256          VARCHAR(64),
    uploaded_by     UUID REFERENCES tenant_common.users(id),
    uploaded_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    change_note     TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_file_versions_file_ver ON tenant_common.file_versions(file_id, version);

CREATE TABLE IF NOT EXISTS tenant_common.share_links (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id),
    file_id         UUID REFERENCES tenant_common.files(id),
    folder_id       UUID REFERENCES tenant_common.folders(id),
    token           VARCHAR(64) NOT NULL UNIQUE,
    password_hash   VARCHAR(255),
    expires_at      TIMESTAMPTZ,
    max_downloads   INTEGER,
    download_count  INTEGER DEFAULT 0,
    created_by      UUID REFERENCES tenant_common.users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_share_links_token ON tenant_common.share_links(token);

CREATE TABLE IF NOT EXISTS tenant_common.subscriptions (
    id                      UUID PRIMARY KEY,
    tenant_id               UUID NOT NULL REFERENCES public.tenants(id),
    firm_id                 UUID NOT NULL REFERENCES tenant_common.firms(id),
    stripe_customer_id      VARCHAR(255),
    stripe_sub_id           VARCHAR(255),
    plan_tier               VARCHAR(50) NOT NULL,
    status                  VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    current_period_start    TIMESTAMPTZ,
    current_period_end      TIMESTAMPTZ,
    cancel_at_period_end    BOOLEAN DEFAULT FALSE,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_subscriptions_firm ON tenant_common.subscriptions(firm_id);

CREATE TABLE IF NOT EXISTS tenant_common.outbox_events (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id),
    aggregate_type  VARCHAR(100) NOT NULL,
    aggregate_id    UUID NOT NULL,
    event_type      VARCHAR(100) NOT NULL,
    payload         JSONB NOT NULL,
    headers         JSONB DEFAULT '{}'::jsonb,
    published       BOOLEAN DEFAULT FALSE,
    published_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    retry_count     INTEGER DEFAULT 0,
    last_error      TEXT
);
CREATE INDEX IF NOT EXISTS idx_outbox_unpublished ON tenant_common.outbox_events(published, created_at) WHERE published = FALSE;
CREATE INDEX IF NOT EXISTS idx_outbox_aggregate ON tenant_common.outbox_events(aggregate_type, aggregate_id);

-- System role catalog. roles.firm_id is a NOT NULL FK -> firms(id), and every
-- role PK must be unique, so seed a platform tenant + firm as the FK target and
-- give each role a distinct id. Idempotent via ON CONFLICT DO NOTHING.
INSERT INTO public.tenants (id, schema_name, firm_name) VALUES
    ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'platform', 'Haawks Platform')
ON CONFLICT DO NOTHING;

INSERT INTO tenant_common.firms (id, tenant_id, name, email) VALUES
    ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'Platform', 'platform@nexora.example')
ON CONFLICT DO NOTHING;

INSERT INTO tenant_common.roles (id, firm_id, name, description, permissions, is_system) VALUES
    ('cccccccc-0000-0000-0000-000000000001', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'ADMIN',      'Full firm access',                        '["*"]', true),
    ('cccccccc-0000-0000-0000-000000000002', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'PARTNER',     'Partner-level access',                    '["files:read","files:write","clients:read","clients:write","reports:read"]', true),
    ('cccccccc-0000-0000-0000-000000000003', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'ACCOUNTANT', 'Accountant access',                       '["files:read","files:write","clients:read","reports:read"]', true),
    ('cccccccc-0000-0000-0000-000000000004', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'CLIENT',      'Client portal access',                    '["files:read","documents:read"]', true),
    ('cccccccc-0000-0000-0000-000000000005', 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'READ_ONLY',   'View-only access',                        '["files:read","clients:read"]', true)
ON CONFLICT DO NOTHING;