-- H2 test schema (PostgreSQL compatibility mode; applied via
-- spring.sql.init in the `test` profile — no RLS/GUC layer on H2).
-- Mirrors capture-service V1__document_processing_jobs.sql plus the minimal
-- `tenant_common.files` columns the ownership lookup reads.
--
-- All UUID-ish columns are VARCHAR(36) and all timestamps TIMESTAMP: the
-- store binds every parameter as a String/Instant, so this keeps H2's type
-- coercion out of the way while the production DDL keeps native UUID /
-- TIMESTAMPTZ (V1 migration).

CREATE SCHEMA IF NOT EXISTS tenant_common;

CREATE TABLE IF NOT EXISTS tenant_common.document_processing_jobs (
    id                 VARCHAR(36) PRIMARY KEY,
    event_id           VARCHAR(128) NOT NULL,
    tenant_id          VARCHAR(36) NOT NULL,
    firm_id            VARCHAR(36) NOT NULL,
    document_id        VARCHAR(36) NOT NULL,
    client_file_id     VARCHAR(36),
    expected_sha256    VARCHAR(64),
    verified_sha256    VARCHAR(64),
    status             VARCHAR(20) NOT NULL DEFAULT 'QUEUED',
    retries            INTEGER NOT NULL DEFAULT 0,
    last_error         TEXT,
    enqueued_at        TIMESTAMP NOT NULL DEFAULT NOW(),
    started_at         TIMESTAMP,
    finished_at         TIMESTAMP,
    next_retry_at      TIMESTAMP,
    CONSTRAINT uq_dpj_tenant_event UNIQUE (tenant_id, event_id)
);

-- V9 (H2 mirror): one row per processing attempt — the ordered retry
-- history a job's `retries` counter collapses.
CREATE TABLE IF NOT EXISTS tenant_common.document_processing_job_attempts (
    id               VARCHAR(36) PRIMARY KEY,
    tenant_id        VARCHAR(36) NOT NULL,
    firm_id          VARCHAR(36) NOT NULL,
    event_id         VARCHAR(128) NOT NULL,
    attempt_number   INTEGER NOT NULL,
    outcome          VARCHAR(20) NOT NULL,
    reason           TEXT,
    occurred_at      TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS tenant_common.files (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    client_file_id  VARCHAR(36),
    storage_key     VARCHAR(500) NOT NULL,
    storage_backend VARCHAR(50) DEFAULT 'wasabi',
    filename        VARCHAR(500) NOT NULL DEFAULT '',
    mime_type       VARCHAR(100),
    -- V28's original_name (the capture-time filename; the review queue's
    -- "Original filename" content, §4).
    original_name   VARCHAR(500),
    -- V28's folder association: the filing stage moves a document by
    -- pointing this column at the destination folder (never copying the
    -- storage object).
    folder_id       VARCHAR(36),
    deleted_at      TIMESTAMP,
    -- Sprint 6 (F3 discovery/search): the V1 + V28 columns the staff
    -- search projects (upload time/size, lifecycle status, star, version).
    -- Plain defaults mirror the production DDL so seed inserts that omit
    -- them still carry the values the search filters on.
    version         INTEGER NOT NULL DEFAULT 1,
    is_latest       BOOLEAN NOT NULL DEFAULT TRUE,
    size_bytes      BIGINT NOT NULL DEFAULT 0,
    uploaded_at     TIMESTAMP NOT NULL DEFAULT NOW(),
    status          VARCHAR(20) NOT NULL DEFAULT 'REQUESTED',
    is_starred      BOOLEAN NOT NULL DEFAULT FALSE
);

-- Sprint 6 (F3 "capture log highlights"): mirrors core-app V31's
-- document_captures capture registry (UUID → VARCHAR(36),
-- TIMESTAMPTZ → TIMESTAMP). The capture-log feed reads it read-only;
-- tests seed rows directly (the connector/import channels that INSERT in
-- production are out of scope for the read feed).
CREATE TABLE IF NOT EXISTS tenant_common.document_captures (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    document_id     VARCHAR(36) NOT NULL,
    client_file_id  VARCHAR(36) NOT NULL,
    client_id       VARCHAR(36),
    version         INTEGER NOT NULL,
    original_name   VARCHAR(500) NOT NULL,
    mime_type       VARCHAR(100),
    size_bytes      BIGINT,
    sha256          VARCHAR(64),
    storage_key     VARCHAR(500) NOT NULL,
    storage_backend VARCHAR(50) NOT NULL DEFAULT 'wasabi',
    uploaded_by     VARCHAR(36),
    upload_source   VARCHAR(50) NOT NULL DEFAULT 'client_file_upload',
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    last_error      TEXT,
    registered_at   TIMESTAMP NOT NULL DEFAULT NOW(),
    captured_at     TIMESTAMP,
    consumed_at     TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_dcap_doc_version UNIQUE (document_id, version)
);

-- V4 (test mirror): OCR extraction results. JSONB is not H2 — the store
-- binds/reads `pages` and `method_counts` as plain CLOBs on this profile
-- (PostgreSQL keeps the native JSONB in the production DDL).
CREATE TABLE IF NOT EXISTS tenant_common.extraction_results (
    id              VARCHAR(36) PRIMARY KEY,
    event_id        VARCHAR(128) NOT NULL,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    document_id     VARCHAR(36) NOT NULL,
    status          VARCHAR(20) NOT NULL,
    file_type       VARCHAR(20),
    total_pages     INTEGER,
    failed_pages    INTEGER NOT NULL DEFAULT 0,
    fallback_pages  INTEGER NOT NULL DEFAULT 0,
    avg_confidence  DOUBLE PRECISION,
    pages           CLOB,
    combined        CLOB,
    method_counts   CLOB,
    elapsed_ms      BIGINT,
    last_error      CLOB,
    extracted_at    TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_extraction_event UNIQUE (tenant_id, event_id)
);

-- Minimal mirrors of the client-management tables matching READS. `clients`
-- mirrors V21's shape; `emails` is TEXT[] in Postgres and the store reads it
-- via getString (a '{a@b,c@d}' literal); H2 stores that same literal in a
-- plain TEXT column. `metadata` is JSONB in Postgres / TEXT in H2 (the
-- client-matching keys registration_number / client_reference live there —
-- core-app has no dedicated columns for them, V21 shape).
CREATE TABLE IF NOT EXISTS tenant_common.clients (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    name            VARCHAR(255) NOT NULL,
    client_type     VARCHAR(50) DEFAULT 'LIMITED_COMPANY',
    emails          TEXT NOT NULL DEFAULT '{}',
    phone           VARCHAR(30),
    postcode        VARCHAR(20),
    status          VARCHAR(50) DEFAULT 'ACTIVE',
    metadata        TEXT NOT NULL DEFAULT '{}',
    deleted_at      TIMESTAMP
);

CREATE TABLE IF NOT EXISTS tenant_common.client_files (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    client_id       VARCHAR(36) NOT NULL,
    -- V22: the "every client has exactly ONE dedicated file" invariant is
    -- carried by matter_ref ('DEFAULT'); the filing stage resolves the
    -- destination client file through this column.
    matter_ref      VARCHAR(50),
    name            VARCHAR(255),
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    deleted_at      TIMESTAMP
);

-- V1 folders tree (the filing destination). H2 keeps the live-tree
-- uniqueness as a plain (tenant, client_file, path) unique index — in the
-- test schema deleted_at is always NULL, so the Postgres partial index
-- (… WHERE deleted_at IS NULL) collapses to the same constraint.
CREATE TABLE IF NOT EXISTS tenant_common.folders (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    client_file_id  VARCHAR(36),
    name            VARCHAR(255) NOT NULL,
    parent_id       VARCHAR(36),
    path            TEXT NOT NULL,
    sort_order      INTEGER NOT NULL DEFAULT 0,
    created_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    deleted_at      TIMESTAMP,
    CONSTRAINT uq_folders_tenant_cf_path UNIQUE (tenant_id, client_file_id, path)
);

-- V8 object-level grants (the filing actor must hold a live WRITE grant on
-- the destination client file — direct grant OR work-group membership).
CREATE TABLE IF NOT EXISTS tenant_common.client_file_grants (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    user_id         VARCHAR(36) NOT NULL,
    client_file_id  VARCHAR(36) NOT NULL,
    permission      VARCHAR(50) NOT NULL DEFAULT 'read',
    granted_by      VARCHAR(36),
    granted_at      TIMESTAMP NOT NULL DEFAULT NOW(),
    expires_at      TIMESTAMP,
    revoked_at      TIMESTAMP,
    created_at      TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS tenant_common.work_group_members (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    work_group_id   VARCHAR(36) NOT NULL,
    user_id         VARCHAR(36) NOT NULL,
    client_file_id  VARCHAR(36),
    permission      VARCHAR(50) NOT NULL DEFAULT 'read',
    joined_at       TIMESTAMP NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMP NOT NULL DEFAULT NOW()
);

-- Mirrors capture-service V2__document_metadata.sql. H2 (PostgreSQL mode)
-- accepts JSON/JSONB column types with plain string binding (probed); the
-- production DDL uses JSONB natively.
CREATE TABLE IF NOT EXISTS tenant_common.document_metadata (
    id               VARCHAR(36) PRIMARY KEY,
    tenant_id        VARCHAR(36) NOT NULL,
    firm_id          VARCHAR(36) NOT NULL,
    document_id      VARCHAR(36) NOT NULL,
    document_version INTEGER NOT NULL DEFAULT 1,
    client_file_id   VARCHAR(36),
    ocr_event_id     VARCHAR(128),
    text_sha256      VARCHAR(64),
    status           VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    errors           TEXT,
    -- H2 stores these as TEXT (not JSONB): H2's JSON/JSONB types hand
    -- getString() back an escaped JSON string literal ("{\"a\":1}"), which
    -- Jackson cannot re-parse. TEXT returns the JSON verbatim on both H2 and
    -- PostgreSQL, so the store's string bind + getString round-trips cleanly.
    metadata         TEXT NOT NULL DEFAULT '{}',
    provenance       TEXT NOT NULL DEFAULT '{}',
    extracted_at     TIMESTAMP,
    updated_at       TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_dm_tenant_doc UNIQUE (tenant_id, document_id)
);

-- Mirrors capture-service V3__document_classification.sql (same TEXT-for-JSONB
-- substitution; UUID → VARCHAR(36), TIMESTAMPTZ → TIMESTAMP).
CREATE TABLE IF NOT EXISTS tenant_common.document_classification (
    id                          VARCHAR(36) PRIMARY KEY,
    tenant_id                   VARCHAR(36) NOT NULL,
    firm_id                     VARCHAR(36) NOT NULL,
    document_id                 VARCHAR(36) NOT NULL,
    ocr_event_id                VARCHAR(128),
    document_type               VARCHAR(50),
    category                    VARCHAR(40),
    classification_status       VARCHAR(20) NOT NULL,
    classification_confidence   NUMERIC(4,2),
    matching_status             VARCHAR(20) NOT NULL,
    matched_client_id           VARCHAR(36),
    matching_confidence         NUMERIC(4,2),
    result                      TEXT NOT NULL DEFAULT '{}',
    document_excerpt            TEXT,
    errors                      TEXT,
    processed_at                TIMESTAMP,
    updated_at                  TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_dcl_tenant_doc UNIQUE (tenant_id, document_id)
);

-- Mirrors capture-service V5__document_confidence_review.sql (same
-- TEXT-for-JSONB substitution; UUID → VARCHAR(36), TIMESTAMPTZ → TIMESTAMP).
-- Review decisions also seal into the shared audit_events chain — the H2
-- mirror keeps just the columns the capture-side audit writer reads/writes
-- (the chain head + append), not the core-app reader's.
CREATE TABLE IF NOT EXISTS tenant_common.document_confidence (
    id                          VARCHAR(36) PRIMARY KEY,
    tenant_id                   VARCHAR(36) NOT NULL,
    firm_id                     VARCHAR(36) NOT NULL,
    document_id                 VARCHAR(36) NOT NULL,
    ocr_event_id                VARCHAR(128),
    decision                    VARCHAR(20) NOT NULL,
    classification_confidence   NUMERIC(4,2),
    matching_confidence         NUMERIC(4,2),
    result                      TEXT NOT NULL DEFAULT '{}',
    processed_at                TIMESTAMP,
    updated_at                  TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_dcf_tenant_doc UNIQUE (tenant_id, document_id)
);

CREATE TABLE IF NOT EXISTS tenant_common.document_review_queue (
    id                          VARCHAR(36) PRIMARY KEY,
    tenant_id                   VARCHAR(36) NOT NULL,
    firm_id                     VARCHAR(36) NOT NULL,
    document_id                 VARCHAR(36) NOT NULL,
    original_filename           VARCHAR(500),
    document_type               VARCHAR(50),
    category                    VARCHAR(40),
    metadata                    TEXT NOT NULL DEFAULT '{}',
    classification_confidence   NUMERIC(4,2),
    client_matching_confidence  NUMERIC(4,2),
    suggested_client_id         VARCHAR(36),
    review_reason               TEXT,
    enqueued_at                 TIMESTAMP NOT NULL DEFAULT NOW(),
    status                      VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    assigned_client_id          VARCHAR(36),
    assigned_document_type      VARCHAR(50),
    assigned_category           VARCHAR(40),
    reviewer_user_id            VARCHAR(36),
    review_notes                TEXT,
    reviewed_at                 TIMESTAMP,
    updated_at                  TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_drq_tenant_doc UNIQUE (tenant_id, document_id)
);

-- Mirrors of the team-member tables matching ReviewAuthorization READS
-- (V3 users/roles/user_roles; `roles.permissions` is JSONB in Postgres /
-- TEXT in H2 — read via getString + Jackson on both).
CREATE TABLE IF NOT EXISTS tenant_common.users (
    id              VARCHAR(36) PRIMARY KEY,
    tenant_id       VARCHAR(36) NOT NULL,
    firm_id         VARCHAR(36) NOT NULL,
    email           VARCHAR(255) NOT NULL,
    status          VARCHAR(50) NOT NULL DEFAULT 'ACTIVE',
    deleted_at      TIMESTAMP,
    role_id         VARCHAR(36)
);

CREATE TABLE IF NOT EXISTS tenant_common.roles (
    id              VARCHAR(36) PRIMARY KEY,
    firm_id         VARCHAR(36) NOT NULL,
    name            VARCHAR(100) NOT NULL,
    permissions     TEXT NOT NULL DEFAULT '[]',
    is_system       BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE IF NOT EXISTS tenant_common.user_roles (
    user_id         VARCHAR(36) NOT NULL,
    role_id         VARCHAR(36) NOT NULL,
    PRIMARY KEY (user_id, role_id)
);

-- Minimal mirror of the shared audit chain (tenant_common.audit_events) as
-- the capture-side audit writer touches it. H2 keeps it plain (no chain
-- verification in tests; the real verification runs against Postgres).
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

-- Mirrors capture-service V6__filing_corrections.sql (the staff-correction
-- log + the filing placement record; UUID → VARCHAR(36), TIMESTAMPTZ →
-- TIMESTAMP, same TEXT-for-JSONB conventions).
CREATE TABLE IF NOT EXISTS tenant_common.document_corrections (
    id               VARCHAR(36) PRIMARY KEY,
    tenant_id        VARCHAR(36) NOT NULL,
    firm_id          VARCHAR(36) NOT NULL,
    document_id      VARCHAR(36) NOT NULL,
    field            VARCHAR(64) NOT NULL,
    original_value   TEXT,
    corrected_value  TEXT NOT NULL,
    corrected_by     VARCHAR(36) NOT NULL,
    reason           TEXT,
    version          INTEGER NOT NULL,
    corrected_at     TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_corrections_doc_field_version
        UNIQUE (tenant_id, document_id, field, version)
);

CREATE TABLE IF NOT EXISTS tenant_common.document_filing (
    id                   VARCHAR(36) PRIMARY KEY,
    tenant_id            VARCHAR(36) NOT NULL,
    firm_id              VARCHAR(36) NOT NULL,
    document_id          VARCHAR(36) NOT NULL,
    client_id            VARCHAR(36),
    client_file_id       VARCHAR(36),
    final_folder_id      VARCHAR(36),
    final_folder_path    TEXT,
    document_type        VARCHAR(50),
    category             VARCHAR(40),
    financial_year       VARCHAR(32),
    method               VARCHAR(20) NOT NULL DEFAULT 'STAFF_ASSISTED',
    approved_by          VARCHAR(36),
    filed_by             VARCHAR(36),
    original_filename    VARCHAR(500),
    original_storage_key VARCHAR(500),
    captured_at          TIMESTAMP,
    filed_at             TIMESTAMP,
    status               VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    last_error           TEXT,
    attempts             INTEGER NOT NULL DEFAULT 0,
    created_at           TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_filing_tenant_doc UNIQUE (tenant_id, document_id)
);
