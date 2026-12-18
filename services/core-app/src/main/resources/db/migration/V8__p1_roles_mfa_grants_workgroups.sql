-- V8: P1 role model (Staff + Firm Admin), MFA device tracking,
--      client-file grants, work groups, and tasks.
-- Idempotent: every INSERT uses ON CONFLICT DO NOTHING;
-- every ALTER POLICY guards with DROP-IF-EXISTS.

-- ── FIRM_ADMIN system role ──────────────────────────────────────────────────
-- The architecture defines exactly two P1 firm roles: STAFF and FIRM_ADMIN.
-- The platform seed in V1 used "ADMIN"; we add "FIRM_ADMIN" alongside it
-- so existing firms can migrate and new firms get the correct catalog.
INSERT INTO tenant_common.roles (id, firm_id, name, description, permissions, is_system)
SELECT gen_random_uuid(), 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'FIRM_ADMIN', 'Full firm administrative access', '["*"]', true
WHERE NOT EXISTS (
    SELECT 1 FROM tenant_common.roles
    WHERE firm_id = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb' AND name = 'FIRM_ADMIN'
);

-- ── MFA: user_devices table ──────────────────────────────────────────────────
-- Tracks enrolled devices for MFA challenge and the "review active devices"
-- / "end sessions" / "auto-lock timer" requirements (§7).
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

-- ── Client-file grants ───────────────────────────────────────────────────────
-- Object-level access: which user can read/write which client file.
-- §405: "Staff start with no client-file grant."
CREATE TABLE IF NOT EXISTS tenant_common.client_file_grants (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    user_id         UUID NOT NULL REFERENCES tenant_common.users(id) ON DELETE CASCADE,
    client_file_id  UUID NOT NULL REFERENCES tenant_common.client_files(id) ON DELETE CASCADE,
    permission      VARCHAR(50) NOT NULL DEFAULT 'read',
    granted_by     UUID REFERENCES tenant_common.users(id),
    granted_at     TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at     TIMESTAMPTZ,
    revoked_at     TIMESTAMPTZ,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_client_file_grants_user ON tenant_common.client_file_grants(user_id);
CREATE INDEX IF NOT EXISTS idx_client_file_grants_file ON tenant_common.client_file_grants(client_file_id);

ALTER TABLE tenant_common.client_file_grants ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS client_file_grant_tenant_isolation ON tenant_common.client_file_grants;
CREATE POLICY client_file_grant_tenant_isolation ON tenant_common.client_file_grants
    USING (tenant_id = current_setting('app.current_tenant')::uuid);

-- ── Work Groups ──────────────────────────────────────────────────────────────
-- §407: "A Work Group links a client or engagement, members, scoped
-- client-file grant, conversation and tasks."
CREATE TABLE IF NOT EXISTS tenant_common.work_groups (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    name            VARCHAR(255) NOT NULL,
    description     TEXT,
    client_id       UUID REFERENCES tenant_common.client_parties(id),
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    archived_at     TIMESTAMPTZ,
    created_by      UUID REFERENCES tenant_common.users(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_work_groups_firm ON tenant_common.work_groups(firm_id);
CREATE INDEX IF NOT EXISTS idx_work_groups_client ON tenant_common.work_groups(client_id);

ALTER TABLE tenant_common.work_groups ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS work_group_tenant_isolation ON tenant_common.work_groups;
CREATE POLICY work_group_tenant_isolation ON tenant_common.work_groups
    USING (tenant_id = current_setting('app.current_tenant')::uuid);

-- Work group members (with optional scoped client-file grant).
-- tenant_id/firm_id: the entity carries both (Hibernate ddl-auto=validate),
-- so the table must too; RLS follows the shared-database pattern.
CREATE TABLE IF NOT EXISTS tenant_common.work_group_members (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    work_group_id   UUID NOT NULL REFERENCES tenant_common.work_groups(id) ON DELETE CASCADE,
    user_id         UUID NOT NULL REFERENCES tenant_common.users(id) ON DELETE CASCADE,
    client_file_id  UUID REFERENCES tenant_common.client_files(id),
    permission      VARCHAR(50) NOT NULL DEFAULT 'read',
    joined_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
-- Safety net for any DB that partially applied an earlier V8 draft:
ALTER TABLE tenant_common.work_group_members
    ADD COLUMN IF NOT EXISTS tenant_id UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS firm_id   UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE;
CREATE UNIQUE INDEX IF NOT EXISTS idx_work_group_members_unique
    ON tenant_common.work_group_members(work_group_id, user_id);
CREATE INDEX IF NOT EXISTS idx_work_group_members_user ON tenant_common.work_group_members(user_id);

ALTER TABLE tenant_common.work_group_members ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS work_group_member_tenant_isolation ON tenant_common.work_group_members;
CREATE POLICY work_group_member_tenant_isolation ON tenant_common.work_group_members
    USING (tenant_id = current_setting('app.current_tenant')::uuid);

-- ── Tasks ────────────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS tenant_common.tasks (
    id              UUID PRIMARY KEY,
    tenant_id       UUID NOT NULL REFERENCES public.tenants(id) ON DELETE CASCADE,
    firm_id         UUID NOT NULL REFERENCES tenant_common.firms(id) ON DELETE CASCADE,
    work_group_id   UUID REFERENCES tenant_common.work_groups(id),
    title           VARCHAR(255) NOT NULL,
    description     TEXT,
    assignee_id     UUID REFERENCES tenant_common.users(id),
    due_date        TIMESTAMPTZ,
    priority        VARCHAR(50) NOT NULL DEFAULT 'MEDIUM',
    status          VARCHAR(50) NOT NULL DEFAULT 'OPEN',
    created_by      UUID REFERENCES tenant_common.users(id),
    -- §407: "Tasks retain... links to documents, email or checklist items"
    document_id     UUID REFERENCES tenant_common.files(id),
    email_id        UUID,
    checklist_item_id UUID,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    completed_at    TIMESTAMPTZ,
    deleted_at      TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_tasks_work_group ON tenant_common.tasks(work_group_id);
CREATE INDEX IF NOT EXISTS idx_tasks_assignee ON tenant_common.tasks(assignee_id);
CREATE INDEX IF NOT EXISTS idx_tasks_firm ON tenant_common.tasks(firm_id);

ALTER TABLE tenant_common.tasks ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS task_tenant_isolation ON tenant_common.tasks;
CREATE POLICY task_tenant_isolation ON tenant_common.tasks
    USING (tenant_id = current_setting('app.current_tenant')::uuid);
