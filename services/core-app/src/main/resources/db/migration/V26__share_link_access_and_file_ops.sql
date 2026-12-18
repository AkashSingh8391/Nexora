-- V26: Sprint 3 close — share-link analytics + file-ops columns + firm
-- share/recycle policy settings + external (tenant-less) share-link resolver.
--
-- Closes the S3 day-1 plan's "V11" gap-analysis row (renumbered to V26;
-- V10–V25 are taken by other sprints' migrations in this shared DB).
--
--   1. tenant_common.share_link_access
--      Who/when/what of each share-link use: the acting user (NULL for an
--      anonymous external visitor), an optional external label, a preview-bot
--      flag, the access kind, and the link's download counter at access time.
--      Read-mostly analytics (§10 "access analytics recorded"); RLS-scoped
--      like every other tenant table.
--
--   2. tenant_common.files retention columns
--      retention_until: while this is in the future the document is under an
--      active retention (legal hold, 7-year accounting retention, …) and
--      deletion is REFUSED (§7.4/§8 "retention-aware delete refusal").
--      NULL = deletable. Minimal testable posture (open decision §5.2): the
--      admin endpoint POST /files/{id}/retention sets it explicitly; no
--      global implicit retention is baked in.
--
--   3. tenant_common.firms share/recycle policy settings (§10)
--      share_link_max_expiry_days — links may not outlive this window
--      (NULL = no ceiling)
--      share_watermark_enabled   — per-viewer watermark on shared views is
--      policy-gated (open decision §5.3: default OFF)
--      recycle_bin_recovery_days — how long soft-deleted items stay
--      restorable before they become purge-eligible (default 30)
--
-- Idempotent + convergent (V9 style): CREATE TABLE IF NOT EXISTS,
-- ADD COLUMN IF NOT EXISTS.
--
--   4. External share-link access (open decision: SECURITY DEFINER).
--      A share link is followed by an EXTERNAL visitor with no tenant JWT —
--      an empty tenant GUC, and share_links is RLS-force-scoped (V9), so the
--      app role cannot read the link row directly. The resolver below is
--      owned by the migration role (BYPASSRLS: haawks_migrator in prod, the
--      DB owner in dev — the same precedent as V11/V14's outbox claim
--      function) and is the ONLY tenant-less read of share_links the app
--      issues. It validates token + not-revoked + expiry + max-downloads in
--      one statement and returns the link + its file metadata. The password
--      is deliberately NOT checked here: Postgres has no native bcrypt, so
--      ShareLinkService verifies `password_hash` in Java (jbcrypt, the same
--      scheme TeamService uses for temp passwords) and streams only on a
--      match. On a mismatch it returns a generic 403 so a wrong password
--      does not confirm that a password is set.

CREATE TABLE IF NOT EXISTS tenant_common.share_link_access (
    id               UUID PRIMARY KEY,
    tenant_id        UUID NOT NULL REFERENCES public.tenants(id),
    firm_id          UUID NOT NULL REFERENCES tenant_common.firms(id),
    share_link_id    UUID NOT NULL REFERENCES tenant_common.share_links(id) ON DELETE CASCADE,
    /** NULL = anonymous external visitor; set when a signed-in member used the link. */
    accessed_by      UUID REFERENCES tenant_common.users(id),
    external_label   VARCHAR(255),
    is_preview_bot   BOOLEAN NOT NULL DEFAULT FALSE,
    access_kind      VARCHAR(20) NOT NULL CHECK (access_kind IN ('VIEW', 'DOWNLOAD')),
    download_count   INTEGER NOT NULL DEFAULT 0,
    accessed_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_share_link_access_link
    ON tenant_common.share_link_access(share_link_id, accessed_at DESC);

ALTER TABLE IF EXISTS tenant_common.files
    ADD COLUMN IF NOT EXISTS retention_until TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS retention_class VARCHAR(50);

-- V1's share_links table predates the view/download distinction; record the
-- requested access kind per link so the UI + analytics can tell them apart.
ALTER TABLE IF EXISTS tenant_common.share_links
    ADD COLUMN IF NOT EXISTS access_kind VARCHAR(20) NOT NULL DEFAULT 'DOWNLOAD'
    CHECK (access_kind IN ('VIEW', 'DOWNLOAD'));

ALTER TABLE IF EXISTS tenant_common.firms
    ADD COLUMN IF NOT EXISTS share_link_max_expiry_days SMALLINT,
    ADD COLUMN IF NOT EXISTS share_watermark_enabled    BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS recycle_bin_recovery_days  SMALLINT NOT NULL DEFAULT 30;

-- RLS for the new table (V9 text-compare + FORCE, matching V25's posture).
ALTER TABLE tenant_common.share_link_access ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_common.share_link_access FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS share_link_access_tenant_policy ON tenant_common.share_link_access;
CREATE POLICY share_link_access_tenant_policy ON tenant_common.share_link_access AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

-- Grants: re-assert explicitly for this table (V9's default-privileges only
-- apply to tables created after that statement ran, by the same role).
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE tenant_common.share_link_access TO haawks_app;
GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES ON TABLE tenant_common.share_link_access TO haawks_migrator;

-- External (tenant-less) share-link resolver. SECURITY DEFINER so the owner
-- (migrator / DB owner) can read the RLS-scoped row despite an empty tenant
-- GUC. Returns ZERO rows when the token is unknown, revoked, expired, or
-- over max-downloads — so a missing/wrong token never leaks a file. The
-- optional password is returned as `password_hash` for the app to verify in
-- Java (there is no Postgres-native bcrypt).
CREATE OR REPLACE FUNCTION tenant_common.share_link_resolve(
    p_token TEXT
) RETURNS SETOF RECORD AS $$
DECLARE
    link tenant_common.share_links%ROWTYPE;
BEGIN
    SELECT * INTO link FROM tenant_common.share_links
    WHERE token = p_token AND revoked_at IS NULL;

    IF NOT FOUND THEN
        RETURN;
    END IF;

    IF link.expires_at IS NOT NULL AND link.expires_at <= NOW() THEN
        RETURN;
    END IF;

    IF link.max_downloads IS NOT NULL AND link.download_count >= link.max_downloads THEN
        RETURN;
    END IF;

    RETURN QUERY
    SELECT
        link.id            AS share_link_id,
        link.tenant_id     AS tenant_id,
        link.firm_id       AS firm_id,
        link.file_id       AS file_id,
        link.password_hash IS NOT NULL AS has_password,
        link.password_hash AS password_hash,
        link.max_downloads AS max_downloads,
        link.download_count AS download_count,
        f.id               AS document_id,
        f.original_name    AS original_name,
        f.mime_type        AS mime_type,
        f.size_bytes       AS size_bytes,
        f.sha256           AS sha256,
        f.storage_key      AS storage_key,
        f.storage_backend  AS storage_backend,
        f.version          AS version,
        f.client_file_id   AS client_file_id,
        f.folder_id        AS folder_id,
        f.deleted_at       AS document_deleted_at,
        link.access_kind   AS access_kind,
        firm.share_watermark_enabled AS watermark_enabled
    FROM tenant_common.files f
    LEFT JOIN tenant_common.firms firm ON firm.id = link.firm_id
    WHERE f.id = link.file_id AND f.deleted_at IS NULL;
END;
$$ LANGUAGE plpgsql SECURITY DEFINER;

REVOKE EXECUTE ON FUNCTION tenant_common.share_link_resolve(TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_common.share_link_resolve(TEXT) TO haawks_app, haawks_migrator;

COMMENT ON FUNCTION tenant_common.share_link_resolve(TEXT)
    IS 'External (tenant-less) share-link resolver — the only unauthenticated read path to share_links. Owned by the migrator role (SECURITY DEFINER). Returns 0 rows when the token is unknown, revoked, expired, or over max-downloads. The optional password is returned for Java-side bcrypt verification.';

-- The share-link download counter is owned by the migrator role so an
-- EXTERNAL (tenant-less) visitor can bump it after a successful download.
-- The counter lives on share_links, which is RLS-force-scoped to the app's
-- tenant GUC; an anonymous external download has no tenant bound, so it must
-- go through this DEFINER path. Bumps only while the link is within its
-- max-downloads window (no-op once exhausted), keeping the counter monotonic.
CREATE OR REPLACE FUNCTION tenant_common.share_link_record_download(
    p_link_id UUID,
    p_tenant_id UUID,
    p_firm_id UUID,
    p_access_kind TEXT DEFAULT 'DOWNLOAD'
) RETURNS INTEGER AS $$
DECLARE
    link tenant_common.share_links%ROWTYPE;
    new_count INTEGER;
BEGIN
    -- The function owner (haawks_migrator / DB owner) carries BYPASSRLS
    -- (V9), so no tenant GUC is needed here: the counter + analytics row are
    -- written directly in the link's own tenant scope.
    SELECT * INTO link FROM tenant_common.share_links WHERE id = p_link_id;

    IF NOT FOUND THEN
        RETURN 0;
    END IF;

    IF link.max_downloads IS NOT NULL AND link.download_count < link.max_downloads THEN
        UPDATE tenant_common.share_links
        SET download_count = download_count + 1
        WHERE id = p_link_id
        RETURNING download_count INTO new_count;
    ELSE
        new_count := link.download_count;
    END IF;

    INSERT INTO tenant_common.share_link_access
        (id, tenant_id, firm_id, share_link_id,
         is_preview_bot, access_kind, download_count)
    VALUES
        (gen_random_uuid(), p_tenant_id, p_firm_id, p_link_id,
         FALSE,
         p_access_kind,
         COALESCE(new_count, 0));

    RETURN COALESCE(new_count, 0);
END;
$$ LANGUAGE plpgsql SECURITY DEFINER;

REVOKE EXECUTE ON FUNCTION tenant_common.share_link_record_download(UUID, UUID, UUID, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_common.share_link_record_download(UUID, UUID, UUID, TEXT) TO haawks_app, haawks_migrator;

COMMENT ON FUNCTION tenant_common.share_link_record_download(UUID, UUID, UUID, TEXT)
    IS 'Bumps a share link''s download counter and records a share_link_access row under the link''s own tenant. SECURITY DEFINER (migrator-owned) so an external tenant-less download can count it; no-op once max-downloads is exhausted.';
