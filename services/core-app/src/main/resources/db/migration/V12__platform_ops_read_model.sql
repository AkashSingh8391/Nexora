-- =============================================================================
-- V12: Platform-operations read model (the SYSTEM_ADMIN console backend).
--
-- The platform role (SYSTEM_ADMIN, perms ["platform:read","platform:manage"])
-- is a tenant of the "Haawks Platform" firm, so its ordinary session GUC
-- scopes RLS to platform-tenant rows only. To show CROSS-TENANT operational
-- metadata (firms, verification queue, governance history, subscriptions) the
-- runtime role needs a sanctioned cross-tenant read path that RLS cannot
-- filter.
--
-- That path is exactly these three views:
--   * In PostgreSQL a view ALWAYS executes the underlying query with the
--     VIEW OWNER's privileges (there is no security-invoker option for
--     views — and no `SECURITY DEFINER` clause; that syntax is Oracle's).
--     The views are created by the migration role, which is the RLS-exempt
--     role V9 documents ("BYPASSRLS in production; superuser in local
--     dev") and is "never handed to application traffic". nexora_app
--     (NOBYPASSRLS, the runtime role) only ever touches these views, never
--     the cross-tenant rows directly.
--     NOTE: the migration role therefore must be RLS-exempt for the views
--     to return cross-tenant rows — on the shared team DB that is the
--     `postgres` superuser (DB_USER), in prod the V9 `nexora_migrator`.
--   * Views expose METADATA ONLY (names, counts, statuses, timestamps,
--     plan tiers, audit action/resource + firm/tenant names). No file
--     contents, no email or chat bodies, no outbox payloads — the PRD
--     privacy boundary for platform staff is enforced at the data-model
--     level, not in the controller.
--   * DROP + CREATE at the top level (DDL inside a DO block is not
--     reliable here) plus wrapped GRANTs keep the migration idempotent:
--     a DB where the runtime roles don't exist yet (local dev connects as
--     `postgres` directly) skips the grants without failing the migration.
-- =============================================================================

DROP VIEW IF EXISTS tenant_common.platform_ops_firms;
CREATE VIEW tenant_common.platform_ops_firms AS
SELECT
    f.id                              AS firm_id,
    f.tenant_id,
    f.name                            AS firm_name,
    f.company_number,
    f.city,
    f.postcode,
    f.country,
    f.email                            AS firm_email,
    f.created_at                       AS firm_created_at,
    (SELECT count(*) FROM tenant_common.users u
      WHERE u.firm_id = f.id AND u.deleted_at IS NULL)        AS member_count,
    (SELECT count(*) FROM tenant_common.users u
      WHERE u.firm_id = f.id AND u.deleted_at IS NULL
        AND u.status = 'PENDING')                             AS pending_count,
    s.plan_tier,
    s.status                         AS subscription_status,
    s.current_period_end,
    s.cancel_at_period_end
FROM tenant_common.firms f
LEFT JOIN tenant_common.subscriptions s ON s.firm_id = f.id
WHERE f.deleted_at IS NULL;

DROP VIEW IF EXISTS tenant_common.platform_ops_members;
CREATE VIEW tenant_common.platform_ops_members AS
SELECT
    u.email,
    u.status,
    u.mfa_enabled,
    u.last_login_at,
    u.created_at                       AS user_created_at,
    f.id                               AS firm_id,
    f.name                             AS firm_name,
    f.tenant_id,
    COALESCE(r.name, 'END_USER')       AS role_name
FROM tenant_common.users u
JOIN tenant_common.firms f ON f.id = u.firm_id
LEFT JOIN tenant_common.roles r ON r.id = u.role_id
WHERE u.deleted_at IS NULL;

DROP VIEW IF EXISTS tenant_common.platform_ops_audit;
CREATE VIEW tenant_common.platform_ops_audit AS
SELECT
    a.id,
    a.tenant_id,
    a.firm_id,
    a.action,
    a.resource_type,
    a.occurred_at,
    f.name AS firm_name,
    t.firm_name AS tenant_name
FROM tenant_common.audit_events a
LEFT JOIN tenant_common.firms f ON f.id = a.firm_id
LEFT JOIN public.tenants t ON t.id = a.tenant_id;

-- Runtime role reads the views only; it keeps ZERO new base-table rights.
-- Roles are created by V9; a DB where they don't exist yet (a local dev
-- connecting as the superuser) simply skips the grants — never fails.
DO $$
BEGIN
    BEGIN
        GRANT SELECT ON tenant_common.platform_ops_firms
               TO nexora_app, nexora_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
    BEGIN
        GRANT SELECT ON tenant_common.platform_ops_members
               TO nexora_app, nexora_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
    BEGIN
        GRANT SELECT ON tenant_common.platform_ops_audit
               TO nexora_app, nexora_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
END $$;
