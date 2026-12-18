-- V28 — drive v2: document lifecycle, favourites, folder sharing, storage quota.
--
-- Backs the "Sprint 3+ drive features" batch:
--   1. tenant_common.files.status        — document status strip
--      (REQUESTED → RECEIVED → SIGNED → LOCKED → PAID → ARCHIVED, §7.2).
--      Default REQUESTED: a freshly uploaded document is treated as
--      "requested evidence not yet signed". Backward compatible: existing
--      rows get REQUESTED and nothing else changes.
--   2. tenant_common.files.is_starred  — Star/Favourites (document-level,
--      firm-scoped via RLS; the UI shows a Starred filter).
--   3. tenant_common.share_links.scope — 'DOCUMENT' (default, current
--      behaviour) or 'FOLDER' (link opens the folder's document listing).
--   4. tenant_common.firms.storage_quota_bytes — per-firm storage quota
--      (0 = no limit). The dashboard's used/quota panel reads this; the
--      drive aggregates files.size_bytes per firm.
--
-- No destructive changes; every ADD COLUMN IF NOT EXISTS is idempotent.
BEGIN;

ALTER TABLE tenant_common.files
    ADD COLUMN IF NOT EXISTS status     VARCHAR(20) NOT NULL DEFAULT 'REQUESTED'
        CHECK (status IN ('REQUESTED','RECEIVED','SIGNED','LOCKED','PAID','ARCHIVED')),
    ADD COLUMN IF NOT EXISTS is_starred BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX IF NOT EXISTS idx_files_status ON tenant_common.files(status) WHERE deleted_at IS NULL;

ALTER TABLE tenant_common.share_links
    ADD COLUMN IF NOT EXISTS scope VARCHAR(10) NOT NULL DEFAULT 'DOCUMENT'
        CHECK (scope IN ('DOCUMENT','FOLDER')),
    ADD COLUMN IF NOT EXISTS watermark BOOLEAN;
-- scope=DOCUMENT: file_id set, folder_id NULL (current behaviour).
-- scope=FOLDER: folder_id set, file_id NULL — the link opens the folder's
-- document listing (public share page shows the folder, not one file).
-- watermark: per-link override of the firm-level share_watermark_enabled
-- (NULL = inherit the firm setting). Kept deliberately separate from any
-- Sprint 9 payment-lock work: nothing here touches billing or lock state.

ALTER TABLE tenant_common.firms
    ADD COLUMN IF NOT EXISTS storage_quota_bytes BIGINT NOT NULL DEFAULT 0;

-- Folder-aware resolver: a DOCUMENT-scoped link returns its single row
-- (unchanged semantics); a FOLDER-scoped link returns one row per live
-- document in the folder. Password / expiry / max-downloads gating is the
-- same for both. (V27 created the DOCUMENT-only version; this replaces it.)
--
-- V27's version already exists as a RETURNS TABLE(...) with a *narrower*
-- column list, and PostgreSQL forbids changing a function's return type via
-- "CREATE OR REPLACE" ("cannot change return type of existing function").
-- So we DROP the V27 function first, then CREATE the wider one — the exact
-- DROP+CREATE pattern V27 itself used to replace V26's SETOF RECORD form.
DROP FUNCTION IF EXISTS tenant_common.share_link_resolve(TEXT);
CREATE FUNCTION tenant_common.share_link_resolve(p_token TEXT)
RETURNS TABLE (
    share_link_id     UUID,
    tenant_id         UUID,
    firm_id           UUID,
    file_id           UUID,
    scope             VARCHAR(10),
    watermark_enabled BOOLEAN,
    has_password      BOOLEAN,
    password_hash     VARCHAR(255),
    max_downloads     INTEGER,
    download_count    INTEGER,
    document_id       UUID,
    original_name     VARCHAR(500),
    mime_type         VARCHAR(100),
    size_bytes        BIGINT,
    sha256            VARCHAR(64),
    storage_key       VARCHAR(500),
    storage_backend   VARCHAR(50),
    version           INTEGER,
    client_file_id    UUID,
    folder_id         UUID,
    document_deleted_at TIMESTAMPTZ,
    access_kind       VARCHAR(20)
)
LANGUAGE plpgsql SECURITY DEFINER AS $$
DECLARE
    link tenant_common.share_links%ROWTYPE;
    firm tenant_common.firms%ROWTYPE;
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

    SELECT * INTO firm FROM tenant_common.firms WHERE id = link.firm_id;

    IF link.scope = 'FOLDER' THEN
        IF EXISTS (
            SELECT 1 FROM tenant_common.files f
            WHERE f.folder_id = link.folder_id AND f.tenant_id = link.tenant_id AND f.deleted_at IS NULL
        ) THEN
            RETURN QUERY
            SELECT
                link.id, link.tenant_id, link.firm_id, link.file_id,
                link.scope,
                COALESCE(link.watermark, firm.share_watermark_enabled) AS watermark_enabled,
                link.password_hash IS NOT NULL, link.password_hash,
                link.max_downloads, link.download_count,
                f.id, f.original_name, f.mime_type, f.size_bytes, f.sha256,
                f.storage_key, f.storage_backend, f.version,
                f.client_file_id, f.folder_id, f.deleted_at,
                link.access_kind
            FROM tenant_common.files f
            WHERE f.folder_id = link.folder_id
              AND f.tenant_id = link.tenant_id
              AND f.deleted_at IS NULL;
        ELSE
            -- Valid link but the folder currently holds no live document:
            -- return a single empty row (document_id NULL) so the caller can
            -- tell "folder is empty" from "link not found" (which yields 0
            -- rows). Gating above already handled expiry/revoked/max-downloads.
            RETURN QUERY
            SELECT
                link.id, link.tenant_id, link.firm_id, link.file_id,
                link.scope,
                COALESCE(link.watermark, firm.share_watermark_enabled) AS watermark_enabled,
                link.password_hash IS NOT NULL, link.password_hash,
                link.max_downloads, link.download_count,
                NULL::uuid, NULL, NULL, 0, NULL,
                NULL, NULL, 0,
                (SELECT client_file_id FROM tenant_common.folders x
                  WHERE x.id = link.folder_id AND x.tenant_id = link.tenant_id),
                link.folder_id,
                NULL,
                link.access_kind;
        END IF;
    ELSE
        RETURN QUERY
        SELECT
            link.id, link.tenant_id, link.firm_id, link.file_id,
            link.scope,
            COALESCE(link.watermark, firm.share_watermark_enabled) AS watermark_enabled,
            link.password_hash IS NOT NULL, link.password_hash,
            link.max_downloads, link.download_count,
            f.id, f.original_name, f.mime_type, f.size_bytes, f.sha256,
            f.storage_key, f.storage_backend, f.version,
            f.client_file_id, f.folder_id, f.deleted_at,
            link.access_kind
        FROM tenant_common.files f
        WHERE f.id = link.file_id AND f.deleted_at IS NULL;
    END IF;
END;
$$;

-- The DROP above (required to change the return type) resets the function's
-- grants, so re-assert the exact execute policy V27 established: no PUBLIC,
-- only the app + migrator roles may call the unauthenticated resolver.
REVOKE EXECUTE ON FUNCTION tenant_common.share_link_resolve(TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tenant_common.share_link_resolve(TEXT) TO haawks_app, haawks_migrator;
COMMIT;
