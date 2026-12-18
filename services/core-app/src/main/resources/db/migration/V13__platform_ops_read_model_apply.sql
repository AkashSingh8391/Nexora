-- =============================================================================
-- V13: Re-apply the V12 platform-ops read model for databases where V12's
-- DDL did not land.
--
-- V12 originally wrapped its `DROP/CREATE VIEW` in a `DO $$ ... END $$`
-- PL/pgSQL block. On the shared team Postgres that block was a silent
-- no-op, so Flyway sealed V12 as "success" while the three views were
-- never actually created (a checksum `repair()` at boot then re-aligned the
-- history row, hiding the gap). V12 has now been corrected to top-level DDL,
-- but a sealed V12 row is never re-run by Flyway — so this follow-up
-- re-applies the identical, idempotent view DDL (DROP IF EXISTS + CREATE)
-- and re-asserts the grants.
--
-- Idempotent + convergent: on a fresh DB (V12 already built the views) this
-- just refreshes them; on the shared DB it is what creates them. The GRANTs
-- are wrapped so a DB without the runtime roles still converges.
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

DO $$
BEGIN
    BEGIN
        GRANT SELECT ON tenant_common.platform_ops_firms
               TO haawks_app, haawks_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
    BEGIN
        GRANT SELECT ON tenant_common.platform_ops_members
               TO haawks_app, haawks_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
    BEGIN
        GRANT SELECT ON tenant_common.platform_ops_audit
               TO haawks_app, haawks_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
END $$;
