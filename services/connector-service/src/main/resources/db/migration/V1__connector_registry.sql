-- V1 (connector-service): the connection registry.
--
-- public.connector_connections — firm-level, NOT tenant-RLS'd (mirrors
-- `roles` / `user_roles`, which are firm-scoped public tables; the
-- connection is a firm's consent to one external source). One row per
-- (firm, source_type): the `uq_connector_connections` constraint makes a
-- second connect of the same source an idempotent upsert, not a
-- duplicate.
--
-- The credential token is stored ONLY as an encrypted envelope
-- (`credential_envelope` — AES-GCM base64 ciphertext, key from the
-- deployment's CONNECTOR_CREDENTIAL_KEY env, held by the service,
-- never by a DB role). A ciphertext-only column keeps the "never store
-- plaintext provider credentials" rule structural: no read path in the
-- DB can ever return the raw token.
--
-- No destructive changes; idempotent (IF NOT EXISTS + guarded grants),
-- so re-running on the shared DB is a no-op.
BEGIN;

CREATE TABLE IF NOT EXISTS public.connector_connections (
    id                  UUID PRIMARY KEY,
    firm_id             UUID NOT NULL REFERENCES tenant_common.firms(id),
    source_type         VARCHAR(50) NOT NULL,
    -- Display label chosen by the firm at connect time ("Client Drive").
    source_name         VARCHAR(255),
    -- The consented scope (folder root / date range / file types). Stored
    -- as a JSON envelope so each source type can define its own scope
    -- shape without a schema change. NULL = the source's default scope.
    scope               JSONB,
    -- Connection lifecycle: CONNECTED (live, backfill/capture enabled),
    -- DISCONNECTED (firm revoked consent — no source access; the
    -- credential is wiped, so the source is unreachable),
    -- ERROR (last probe failed; the row stays, backoff applies).
    status              VARCHAR(20) NOT NULL DEFAULT 'CONNECTED'
        CHECK (status IN ('CONNECTED', 'DISCONNECTED', 'ERROR')),
    -- Encrypted provider credential (AES-GCM envelope). The SPI decrypts
    -- it only in-memory, at the source boundary, and never logs it.
    credential_envelope TEXT,
    last_synced_at      TIMESTAMPTZ,
    last_error          TEXT,
    created_by          UUID,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_connector_connections UNIQUE (firm_id, source_type)
);

CREATE INDEX IF NOT EXISTS idx_connector_connections_firm
    ON public.connector_connections(firm_id);

-- Grants: guarded (V7/V11 posture) — a restricted DBA degrades to "the
-- roles don't exist yet" instead of aborting the migration.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.connector_connections TO nexora_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE public.connector_connections TO nexora_migrator;
    END IF;
END
$$;

COMMIT;
