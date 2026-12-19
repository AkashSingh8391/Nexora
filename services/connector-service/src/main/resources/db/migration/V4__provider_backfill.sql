-- V4 (connector-service): Sprint 5 provider backfill support (PRD §6.6 / §6.4).
--
--   1. tenant_common.client_parties + tenant_common.client_files —
--      the backfill's "create client files for every contact BEFORE
--      document backfill begins" step (PRD §6.6 bullet 1, 158-159)
--      needs a durable destination to create rows in. Core's V1 owns
--      the tables; when this service runs standalone on a fresh shared
--      DB it must exist, so the DDL is mirrored here guarded by
--      IF NOT EXISTS (idempotent, no core migration is touched).
--
--   2. tenant_common.connector_provider_events — the §6.4 connector-
--      event landing: the standard event schema (event id, kind,
--      subject, occurred-at, detail) with a per-firm idempotency key
--      (firm_id, event_key): a re-polled Xero invoice status is not
--      stored twice (the same "be de-duplicated by content hash"
--      posture as §6.8, applied to events).
--
-- Both tables: V25/V26/V31 text-compare + FORCE RLS posture, the
-- explicit GRANT blocks mirror V2's.
BEGIN;

-- ── 1) Client records the backfill creates (mirrors core V1) ──────────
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

-- RLS: V25/V26/V31 text-compare + FORCE posture (mirrors core V1).
ALTER TABLE tenant_common.client_parties ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.client_files ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS client_parties_tenant_policy ON tenant_common.client_parties;
CREATE POLICY client_parties_tenant_policy ON tenant_common.client_parties AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));
DROP POLICY IF EXISTS client_files_tenant_policy ON tenant_common.client_files;
CREATE POLICY client_files_tenant_policy ON tenant_common.client_files AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE tenant_common.client_parties TO nexora_app;
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.client_files TO nexora_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.client_parties TO nexora_migrator;
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.client_files TO nexora_migrator;
    END IF;
END
$$;

-- ── 2) The §6.4 connector-event landing ────────────────────────────────
CREATE TABLE IF NOT EXISTS tenant_common.connector_provider_events (
    id           UUID PRIMARY KEY,
    tenant_id    UUID NOT NULL REFERENCES public.tenants(id),
    firm_id      UUID NOT NULL REFERENCES tenant_common.firms(id),
    -- The provider event's own stable id (Xero: the poll-window invoice
    -- id; a source without per-event ids uses its own deterministic key
    -- — see ConnectorEventStore.record). The idempotency key.
    event_key    VARCHAR(500) NOT NULL,
    -- The §6.4 standard schema's kind (the minimum is Xero's
    -- invoice.status.changed; the column is free-form so filing
    -- events / deadlines need no schema change).
    kind         VARCHAR(100) NOT NULL,
    subject      VARCHAR(255),
    occurred_at  TIMESTAMPTZ NOT NULL,
    -- The provider-specific detail envelope (JSON: the invoice number /
    -- status / due date, etc.). TEXT so the H2 mirror round-trips it.
    detail       TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- The re-poll guard: a window re-polled after a crash records the
    -- event ONCE (ON CONFLICT DO NOTHING on Postgres; the portable
    -- check-then-insert in [ConnectorEventStore] on H2).
    CONSTRAINT uq_connector_provider_events UNIQUE (firm_id, event_key)
);

CREATE INDEX IF NOT EXISTS idx_connector_provider_events_firm
    ON tenant_common.connector_provider_events(firm_id, occurred_at);

-- ── 3) The §6.6 "client files from the Xero contact list" link ───────
-- Core's `client_files` has no source-system columns (it is not organised
-- by source — §7.2 "the interface never organises primarily by source
-- system"), so the contact-first step keeps its de-dup key in a SEPARATE
-- link row (the source contact key → the created client party + file). A
-- re-run of the step finds the link and reuses the row (never a second
-- client file per contact). This table only ADJOINs core's tables; it
-- never alters them.
CREATE TABLE IF NOT EXISTS tenant_common.connector_client_file_links (
    id            UUID PRIMARY KEY,
    tenant_id     UUID NOT NULL REFERENCES public.tenants(id),
    firm_id       UUID NOT NULL REFERENCES tenant_common.firms(id),
    source_type   VARCHAR(50) NOT NULL,
    -- The provider contact's stable key (Xero ContactID). The de-dup key
    -- within (firm, source_type): one client party + file per contact.
    source_key    VARCHAR(255) NOT NULL,
    client_party_id UUID NOT NULL REFERENCES tenant_common.client_parties(id),
    client_file_id  UUID NOT NULL REFERENCES tenant_common.client_files(id),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_connector_client_file_links UNIQUE (firm_id, source_type, source_key)
);

CREATE INDEX IF NOT EXISTS idx_connector_client_file_links_firm
    ON tenant_common.connector_client_file_links(firm_id);

ALTER TABLE tenant_common.connector_client_file_links ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.connector_client_file_links FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS connector_client_file_links_tenant_policy ON tenant_common.connector_client_file_links;
CREATE POLICY connector_client_file_links_tenant_policy ON tenant_common.connector_client_file_links AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE tenant_common.connector_client_file_links TO nexora_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.connector_client_file_links TO nexora_migrator;
    END IF;
END
$$;

ALTER TABLE tenant_common.connector_provider_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.connector_provider_events FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS connector_provider_events_tenant_policy ON tenant_common.connector_provider_events;
CREATE POLICY connector_provider_events_tenant_policy ON tenant_common.connector_provider_events AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE tenant_common.connector_provider_events TO nexora_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.connector_provider_events TO nexora_migrator;
    END IF;
END
$$;

COMMIT;
