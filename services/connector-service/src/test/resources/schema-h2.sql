-- H2 test schema (PostgreSQL compatibility mode; applied via
-- spring.sql.init in the `test` profile — no RLS/GUC layer on H2).
--
-- Mirrors connector-service V1/V2 (registry + bulk queue) plus the
-- EXACT pipeline tables the capture handoff reads/writes
-- (files / file_versions / document_captures / outbox_events) and the
-- shared audit chain the recorder seals into.
--
-- Conventions (same as capture-service's schema-h2.sql): UUID-ish columns
-- are VARCHAR(36) and timestamps TIMESTAMP; JSONB columns are TEXT
-- (string bind + getString round-trips verbatim on both backends). No
-- FK constraints are modelled — the store's WHERE-scoping is the whole
-- tenant-isolation story on H2, and the UuidBinds convention
-- (java.util.UUID objects into both UUID and VARCHAR(36) columns) is
-- what keeps one SQL set portable across both.

CREATE SCHEMA IF NOT EXISTS tenant_common;

-- ── V1 mirror: the firm-level connection registry (public schema) ──────
CREATE TABLE IF NOT EXISTS public.connector_connections (
    id                  VARCHAR(36) PRIMARY KEY,
    firm_id             VARCHAR(36) NOT NULL,
    source_type         VARCHAR(50) NOT NULL,
    source_name         VARCHAR(255),
    scope               TEXT,
    status              VARCHAR(20) NOT NULL DEFAULT 'CONNECTED',
    credential_envelope TEXT,
    last_synced_at      TIMESTAMP,
    last_error          TEXT,
    created_by          VARCHAR(36),
    created_at          TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_connector_connections UNIQUE (firm_id, source_type)
);

-- ── V2 mirror: bulk import runs + the per-item queue ────────────────────
CREATE TABLE IF NOT EXISTS tenant_common.bulk_imports (
    id           VARCHAR(36) PRIMARY KEY,
    tenant_id    VARCHAR(36) NOT NULL,
    firm_id      VARCHAR(36) NOT NULL,
    source_name  VARCHAR(255),
    source_kind  VARCHAR(30) NOT NULL DEFAULT 'BULK',
    client_file_id UUID,
    source_path  VARCHAR(500),
    status       VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    total        INTEGER NOT NULL DEFAULT 0,
    captured     INTEGER NOT NULL DEFAULT 0,
    skipped      INTEGER NOT NULL DEFAULT 0,
    failed       INTEGER NOT NULL DEFAULT 0,
    last_error   TEXT,
    started_at   TIMESTAMP,
    finished_at  TIMESTAMP,
    created_by   VARCHAR(36),
    created_at   TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS tenant_common.bulk_import_items (
    id           VARCHAR(36) PRIMARY KEY,
    import_id    VARCHAR(36) NOT NULL,
    tenant_id    VARCHAR(36) NOT NULL,
    firm_id      VARCHAR(36) NOT NULL,
    item_key     VARCHAR(700) NOT NULL,
    file_name    VARCHAR(500),
    mime_type    VARCHAR(100),
    size_bytes   BIGINT,
    sha256       VARCHAR(64),
    document_id  VARCHAR(36),
    status       VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    last_error   TEXT,
    claimed_at   TIMESTAMP,
    attempts     INTEGER NOT NULL DEFAULT 0,
    created_at   TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at   TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_bulk_import_items UNIQUE (import_id, item_key)
);

CREATE INDEX IF NOT EXISTS idx_bulk_import_items_queue
    ON tenant_common.bulk_import_items(status, import_id, created_at);

-- ── Pipeline tables the capture handoff writes (core V1 / V11 / V31) ────
-- The handoff's files INSERT (the V28 shape, only the columns it writes;
-- deleted_at IS NULL is the firmHasSha256 de-dup read's scope).
CREATE TABLE IF NOT EXISTS tenant_common.files (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    -- NULL = unassigned capture (general inbox / matching-driven backfill,
    -- V7) — the same nullable lane core V32 opened for inbox uploads.
    client_file_id  VARCHAR(36),
    folder_id       VARCHAR(36),
    filename        VARCHAR(500) NOT NULL,
    original_name   VARCHAR(500),
    mime_type       VARCHAR(100),
    size_bytes      BIGINT,
    sha256          VARCHAR(64),
    storage_key     VARCHAR(500) NOT NULL,
    storage_backend VARCHAR(50) DEFAULT 'wasabi',
    version         INTEGER NOT NULL DEFAULT 1,
    is_latest       BOOLEAN DEFAULT TRUE,
    uploaded_by     VARCHAR(36),
    uploaded_at     TIMESTAMP NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMP,
    metadata        TEXT DEFAULT '{}'
);

CREATE TABLE IF NOT EXISTS tenant_common.file_versions (
    id              VARCHAR(36) PRIMARY KEY,
    file_id         VARCHAR(36) NOT NULL,
    version         INTEGER NOT NULL,
    filename        VARCHAR(500) NOT NULL,
    storage_key     VARCHAR(500) NOT NULL,
    size_bytes      BIGINT,
    sha256          VARCHAR(64),
    uploaded_at     TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS tenant_common.document_captures (
    id               VARCHAR(36) PRIMARY KEY,
    tenant_id        VARCHAR(36) NOT NULL,
    firm_id          VARCHAR(36) NOT NULL,
    document_id      VARCHAR(36) NOT NULL,
    -- NULL for unassigned captures (V7 matching-driven backfill) — core
    -- V32 made this column nullable in the live schema.
    client_file_id   VARCHAR(36),
    client_id        VARCHAR(36),
    version          INTEGER NOT NULL,
    original_name    VARCHAR(500) NOT NULL,
    mime_type        VARCHAR(100),
    size_bytes       BIGINT,
    sha256           VARCHAR(64),
    storage_key      VARCHAR(500) NOT NULL,
    storage_backend  VARCHAR(50) NOT NULL DEFAULT 'wasabi',
    uploaded_by      VARCHAR(36),
    upload_source    VARCHAR(50) NOT NULL DEFAULT 'client_file_upload',
    status           VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    last_error       TEXT,
    registered_at    TIMESTAMP NOT NULL DEFAULT NOW(),
    captured_at      TIMESTAMP,
    consumed_at      TIMESTAMP,
    updated_at       TIMESTAMP NOT NULL DEFAULT NOW()
);

-- V11 shape (the dispatcher's claim/finish moves these rows:
-- PENDING → PROCESSING → SENT / RETRY / FAILED). JSONB → TEXT.
CREATE TABLE IF NOT EXISTS tenant_common.outbox_events (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    aggregate_type  VARCHAR(100) NOT NULL,
    aggregate_id    VARCHAR(36) NOT NULL,
    event_type      VARCHAR(100) NOT NULL,
    payload         TEXT NOT NULL,
    headers         TEXT DEFAULT '{}',
    published       BOOLEAN DEFAULT FALSE,
    published_at    TIMESTAMP,
    created_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    retry_count     INTEGER DEFAULT 0,
    last_error      TEXT,
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    next_attempt_at TIMESTAMP
);

-- ── V4 mirror: the provider backfill support (§6.6 / §6.4) ───────────
-- The backfill's "client files from the Xero contact list before
-- document backfill begins" step needs both of these (core V1 owns them
-- in production; the H2 mirror carries the exact columns the stores use).
CREATE TABLE IF NOT EXISTS tenant_common.client_parties (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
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
    metadata        TEXT DEFAULT '{}',
    created_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMP
);

-- The §6.4 connector-event landing: the per-firm idempotency key is the
-- re-poll guard (a re-polled window records an event once).
CREATE TABLE IF NOT EXISTS tenant_common.connector_provider_events (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    event_key       VARCHAR(500) NOT NULL,
    kind            VARCHAR(100) NOT NULL,
    subject          VARCHAR(255),
    occurred_at     TIMESTAMP NOT NULL,
    detail          TEXT,
    created_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_connector_provider_events UNIQUE (firm_id, event_key)
);

-- The §6.6 "client files from the Xero contact list" link: one row per
-- (firm, source_type, source contact key) — the re-run de-dup guard
-- (a contact already provisioned is reused, never a second file).
CREATE TABLE IF NOT EXISTS tenant_common.connector_client_file_links (
    id                VARCHAR(36) PRIMARY KEY,
    tenant_id         VARCHAR(36) NOT NULL,
    firm_id           VARCHAR(36) NOT NULL,
    source_type       VARCHAR(50) NOT NULL,
    source_key        VARCHAR(255) NOT NULL,
    client_party_id   VARCHAR(36) NOT NULL,
    client_file_id    VARCHAR(36) NOT NULL,
    created_at        TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_connector_client_file_links UNIQUE (firm_id, source_type, source_key)
);

-- The handoff's destination guard (clientFileExists reads this).
CREATE TABLE IF NOT EXISTS tenant_common.client_files (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    client_id       VARCHAR(36) NOT NULL,
    matter_ref      VARCHAR(50),
    name            VARCHAR(255),
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    deleted_at      TIMESTAMP
);

-- ── The shared audit chain (V1 + V5 hash-link columns; the recorder's
--    exact read/write surface, same mirror shape as capture-service) ────
CREATE TABLE IF NOT EXISTS tenant_common.audit_events (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36),
    firm_id         VARCHAR(36),
    actor_user_id   VARCHAR(36),
    actor_type      VARCHAR(50) NOT NULL,
    action          VARCHAR(100) NOT NULL,
    resource_type   VARCHAR(100) NOT NULL,
    resource_id     VARCHAR(36),
    details         TEXT NOT NULL DEFAULT '{}',
    occurred_at     TIMESTAMP NOT NULL DEFAULT NOW(),
    chain_seq       BIGINT,
    previous_hash   VARCHAR(64),
    event_hash      VARCHAR(64)
);

CREATE TABLE IF NOT EXISTS tenant_common.firms (id UUID PRIMARY KEY, tenant_id UUID NOT NULL, verification_status VARCHAR(50) NOT NULL);

-- V5 / V6 downstream state (capture-service owns the live schema; the
-- connector's H2 mirror only needs these so the reconciliation report can
-- derive the §8 filed / pending-review counts from persisted document
-- state). document_id is VARCHAR(36) to match the H2 mirror's other
-- document-id columns (files.id / bulk_import_items.document_id) so the
-- join `item.document_id = filing.document_id` is type-uniform on H2; the
-- native Postgres tables are real UUIDs and the same join works there.
CREATE TABLE IF NOT EXISTS tenant_common.document_filing (
    id             VARCHAR(36) PRIMARY KEY,
    tenant_id      VARCHAR(36) NOT NULL,
    firm_id        VARCHAR(36) NOT NULL,
    document_id    VARCHAR(36) NOT NULL,
    client_id      VARCHAR(36),
    client_file_id VARCHAR(36),
    status         VARCHAR(20) NOT NULL DEFAULT 'PENDING'
);
CREATE TABLE IF NOT EXISTS tenant_common.document_review_queue (
    id         VARCHAR(36) PRIMARY KEY,
    tenant_id  VARCHAR(36) NOT NULL,
    firm_id    VARCHAR(36) NOT NULL,
    document_id VARCHAR(36) NOT NULL,
    status     VARCHAR(20) NOT NULL DEFAULT 'PENDING'
);
-- §8 OCR / classification state (capture-service owns the live schema; the
-- mirror needs these so the reconciliation report's ocrCompleted /
-- classificationCompleted counts are testable — the same fail-safe
-- derivation as document_filing / document_review_queue above).
CREATE TABLE IF NOT EXISTS tenant_common.extraction_results (
    id           VARCHAR(36) PRIMARY KEY,
    tenant_id    VARCHAR(36) NOT NULL,
    firm_id      VARCHAR(36) NOT NULL,
    document_id  VARCHAR(36) NOT NULL,
    status       VARCHAR(20) NOT NULL DEFAULT 'FAILED'
);
CREATE TABLE IF NOT EXISTS tenant_common.document_classification (
    id                      VARCHAR(36) PRIMARY KEY,
    tenant_id               VARCHAR(36) NOT NULL,
    firm_id                 VARCHAR(36) NOT NULL,
    document_id             VARCHAR(36) NOT NULL,
    classification_status   VARCHAR(20) NOT NULL DEFAULT 'UNCLASSIFIED'
);
