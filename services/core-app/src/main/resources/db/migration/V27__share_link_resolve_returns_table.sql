-- V27: Re-define the external share-link resolver with RETURNS TABLE(...).
--
-- V26 created tenant_common.share_link_resolve as RETURNS SETOF RECORD.
-- PostgreSQL makes a column definition list MANDATORY to call a
-- SETOF RECORD function (`SELECT * FROM fn(...)` with no type information
-- is rejected: "a column definition list is required for functions
-- returning record"), and Spring JDBC cannot supply one. As a result every
-- public share-link request (GET /api/share/{token}, view and download)
-- failed with BadSqlGrammarException → HTTP 500, and the whole §10
-- share-link feature was unusable end-to-end.
--
-- V11's outbox claim function already established the working pattern in
-- this schema (RETURNS TABLE with an explicit column list), so this
-- migration re-creates the SAME function body with the same security
-- model — SECURITY DEFINER, the only untenanted read of the RLS-scoped
-- share_links table — just with a declared return shape. The column list
-- matches ShareLinkService.resolveLink's ResultSet reads and the SQL body
-- positionally.
--
-- Idempotent/convergent: the DROP + CREATE pair is safe on both a fresh DB
-- (nothing to drop) and the shared dev DB (replay after a failed V27 is
-- impossible — Flyway marks it failed and repair is a manual step; on a
-- successful apply the function already exists as TABLE and the DROP+CREATE
-- is a no-op equivalent). The REVOKE/GRANT pair below re-asserts the
-- execute policy (same as V26), so grants survive the re-creation.

DROP FUNCTION IF EXISTS tenant_common.share_link_resolve(TEXT);
CREATE FUNCTION tenant_common.share_link_resolve(
    p_token TEXT
) RETURNS TABLE (
    share_link_id       UUID,
    tenant_id           UUID,
    firm_id             UUID,
    file_id             UUID,
    has_password        BOOLEAN,
    password_hash       VARCHAR(255),
    max_downloads       INTEGER,
    download_count      INTEGER,
    document_id         UUID,
    original_name       VARCHAR(500),
    mime_type           VARCHAR(100),
    size_bytes          BIGINT,
    sha256              VARCHAR(64),
    storage_key         VARCHAR(500),
    storage_backend     VARCHAR(50),
    version             INTEGER,
    client_file_id      UUID,
    folder_id           UUID,
    document_deleted_at TIMESTAMPTZ,
    access_kind         VARCHAR(20),
    watermark_enabled   BOOLEAN
) AS $$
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
    IS 'External (tenant-less) share-link resolver — the only unauthenticated read path to share_links. Owned by the migrator role (SECURITY DEFINER). Returns 0 rows when the token is unknown, revoked, expired, or over max-downloads. V27 re-declared the return type as TABLE(...) — a plain SELECT * FROM fn(...) call requires a declared column list, which SETOF RECORD does not provide.';
