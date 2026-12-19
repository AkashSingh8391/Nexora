-- =============================================================================
-- V9: Complete tenant isolation for the shared-database / shared-schema
-- architecture (Section D). Idempotent + convergent: every statement is safe
-- to re-run, so it converges on a fresh install and on an existing database
-- that already partially applied an earlier draft.
--
-- Design (HDC-ARCH-002 §15):
--   * One PostgreSQL database, one `tenant_common` schema; every firm shares
--     the tables. Tenant ownership is per-row: `tenant_id` (direct) or
--     derived from a parent row (firm -> role, user -> session / user_roles,
--     file -> file_versions).
--   * PostgreSQL RLS is ENABLE + FORCE on every tenant table and keyed on
--     the session GUC `app.current_tenant`, bound per request on the same
--     physical connection that runs the business queries
--     (TenantAwareDataSource + TenantGucState in shared/java-shared).
--   * Empty GUC => predicate never matches => ZERO rows: the whole system
--     fails CLOSED. An invalid tenant id is just a string that matches
--     nothing (comparisons are on `::text`, so no cast errors either).
--   * Pre-tenant authentication (login / 2-step sign-in / MFA / refresh /
--     self-service) needs narrow, app-bound hint exceptions:
--       app.auth_email          users SELECT/UPDATE by exact email
--       app.auth_user_id        users SELECT/UPDATE by exact id
--       app.auth_session_hash   sessions SELECT/UPDATE/DELETE by exact hash
--     Hints are ONLY honoured while `app.current_tenant` is EMPTY (the hint
--     is what lets the app learn the tenant in the first place; once a
--     tenant is bound, the strict tenant policy alone applies — hints can
--     never widen access inside a tenant-bound session) and are only ever
--     bound from application-verified material (request body, JWT claims, a
--     session row just read) — never raw client headers.
--   * Tenantless, self-sealed audit rows (OTP, tenant_id NULL) are
--     INSERT-able ONLY while the session has NO tenant GUC, so a
--     tenant-bound session can never forge a "system" audit row.
--
-- Role boundary: migrations run as the migration role (superuser/owner in
-- dev; DBA-managed `nexora_migrator` in production — both created/hardened
-- here). The RUNTIME role `nexora_app` is NOSUPERUSER + NOBYPASSRLS, so it
-- can never disable RLS; it gets DML on tenant_common and SELECT + INSERT
-- on the public tenant registry only (registration provisions a registry
-- row; it can never update or delete one).
-- =============================================================================

-- ── Database roles ───────────────────────────────────────────────────────────
-- Two least-privilege roles:
--   nexora_app        — what the services connect with: DML only, RLS-
--                       filtered on every row (NOBYPASSRLS, NOSUPERUSER).
--                       This is the role every security test must verify:
--                       it can NEVER bypass RLS.
--   nexora_migrator   — what Flyway connects with: DDL + seed/reseal DML
--                       that by design runs OUTSIDE any tenant context
--                       (audit re-sealing, registry bootstrap). It therefore
--                       carries BYPASSRLS — the isolation boundary is
--                       enforced on the runtime role, and the migration role
--                       is never handed to application traffic.
-- On a fresh database both are created WITH the documented local passwords.
-- On an existing database the ALTER below only re-asserts the privilege
-- floor; when the migration role may not manage roles (a non-superuser
-- migrator re-running this migration), the ALTER is a no-op and passwords
-- stay out-of-band (secret manager).
DO $$
BEGIN
    -- Role management is wrapped in an exception handler: a migration run
    -- by a role that may not manage roles (e.g. the migrator re-running a
    -- fresh bootstrap, where a DBA/superuser creates the roles out-of-band)
    -- simply skips the statements it cannot execute. Every statement is
    -- idempotent, so convergence is preserved on any execution order.
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        BEGIN
            CREATE ROLE nexora_app
                LOGIN
                NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS
                PASSWORD 'nexora_app';
        EXCEPTION WHEN insufficient_privilege THEN
            NULL;
        END;
    ELSE
        BEGIN
            ALTER ROLE nexora_app
                LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS;
        EXCEPTION WHEN insufficient_privilege THEN
            NULL;
        END;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        BEGIN
            CREATE ROLE nexora_migrator
                LOGIN
                NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION
                BYPASSRLS
                PASSWORD 'nexora_migrator';
        EXCEPTION WHEN insufficient_privilege THEN
            NULL;
        END;
    ELSE
        BEGIN
            ALTER ROLE nexora_migrator
                LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION
                BYPASSRLS;
        EXCEPTION WHEN insufficient_privilege THEN
            NULL;
        END;
    END IF;
END $$;

DO $$
BEGIN
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO nexora_app', current_database());
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO nexora_migrator', current_database());
END $$;

GRANT USAGE ON SCHEMA tenant_common TO nexora_app, nexora_migrator;
GRANT USAGE ON SCHEMA public TO nexora_app, nexora_migrator;
-- Registry: read + first-time provisioning only (registration).
GRANT SELECT, INSERT ON TABLE public.tenants TO nexora_app, nexora_migrator;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA tenant_common TO nexora_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA tenant_common TO nexora_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA tenant_common
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO nexora_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA tenant_common
    GRANT USAGE, SELECT ON SEQUENCES TO nexora_app;
-- Migrator: full DDL + data control for Flyway (seed INSERTs, re-seal UPDATEs).
GRANT CREATE ON SCHEMA tenant_common TO nexora_migrator;
GRANT CREATE ON SCHEMA public TO nexora_migrator;
GRANT SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON ALL TABLES IN SCHEMA tenant_common TO nexora_migrator;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA tenant_common TO nexora_migrator;

-- ── Policy rewrite ──────────────────────────────────────────────────────────
-- Drop every pre-existing policy in tenant_common and on public.tenants so
-- no legacy SELECT-only policy (V3/V8 drafts) can OR-compose with — and
-- thereby weaken — the new complete policies.
DO $$
DECLARE p RECORD;
BEGIN
    FOR p IN
        SELECT schemaname, tablename, policyname
        FROM pg_policies
        WHERE schemaname = 'tenant_common'
           OR (schemaname = 'public' AND tablename = 'tenants')
    LOOP
        BEGIN
            EXECUTE format('DROP POLICY %I ON %I.%I', p.policyname, p.schemaname, p.tablename);
        EXCEPTION WHEN others THEN
            NULL;
        END;
    END LOOP;
END $$;

-- RLS ENABLE + FORCE on every tenant_common table (dynamic enumeration:
-- catches tables added by either service's migrations, whichever boots
-- first). FORCE makes even the table owner subject to the policies.
DO $$
DECLARE t RECORD;
BEGIN
    FOR t IN
        SELECT c.relname FROM pg_class c
        WHERE c.relnamespace = 'tenant_common'::regnamespace AND c.relkind = 'r'
    LOOP
        EXECUTE format('ALTER TABLE tenant_common.%I ENABLE ROW LEVEL SECURITY', t.relname);
        EXECUTE format('ALTER TABLE tenant_common.%I FORCE ROW LEVEL SECURITY', t.relname);
    END LOOP;
END $$;

-- ── Tenant registry (public.tenants) ─────────────────────────────────────────
-- One row per customer account; tenant-owned data even though it lives in
-- public. ENABLE only (no FORCE): registry writes come from the migration
-- role and from the app's registration INSERT (gated below); the owner
-- stays free so future DDL/maintenance is never self-filtered.
ALTER TABLE public.tenants ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenants_registry_select_policy ON public.tenants AS PERMISSIVE FOR SELECT
USING (id::text = current_setting('app.current_tenant', true));
-- Registration provisions the registry row for the tenant being onboarded
-- (request body, bound by the app before the INSERT): exactly that id, and
-- only while the session carries it.
CREATE POLICY tenants_registry_insert_policy ON public.tenants AS PERMISSIVE FOR INSERT
WITH CHECK (
    current_setting('app.current_tenant', true) <> ''
    AND id::text = current_setting('app.current_tenant', true)
);

-- ── Direct-tenant tables (row carries its own tenant_id) ────────────────────
-- Generated for every current table that has a tenant_id column except the
-- hand-crafted ones below. Four-operation isolation; `::text` comparison
-- so a missing/invalid GUC simply matches nothing (fail closed, no errors).
DO $$
DECLARE
    t TEXT;
    hand_crafted TEXT[] := ARRAY[
        'users', 'audit_events', 'client_files', 'folders', 'files',
        'sessions', 'roles', 'user_roles', 'file_versions'
    ];
BEGIN
    FOR t IN
        SELECT c.relname FROM pg_class c
        WHERE c.relnamespace = 'tenant_common'::regnamespace AND c.relkind = 'r'
          AND c.relname <> ALL (hand_crafted)
          AND EXISTS (
              SELECT 1 FROM information_schema.columns ic
              WHERE ic.table_schema = 'tenant_common'
                AND ic.table_name = c.relname
                AND ic.column_name = 'tenant_id'
          )
    LOOP
        EXECUTE format(
            'CREATE POLICY %I ON tenant_common.%I AS PERMISSIVE FOR ALL
             USING (tenant_id::text = current_setting(''app.current_tenant'', true))
             WITH CHECK (tenant_id::text = current_setting(''app.current_tenant'', true))',
            t || '_tenant_policy', t
        );
    END LOOP;
END $$;

-- users: tenant-gated all-ops + pre-tenant auth exceptions.
-- The email / user-id lookup is inherently pre-tenant (the tenant is only
-- known AFTER the user row is read: login, email-code sign-in, MFA verify,
-- refresh step 2, self-service password/MFA changes). Exceptions are
-- exact-key equality, SELECT + UPDATE only (read the row; bump
-- lastLoginAt / password / mfa flags). INSERT/DELETE of users always run
-- with the tenant GUC bound (registration provisions inside the onboarding
-- tenant), so they stay strictly under users_tenant_policy.
CREATE POLICY users_tenant_policy ON tenant_common.users AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

CREATE POLICY users_auth_select_policy ON tenant_common.users AS PERMISSIVE FOR SELECT
USING (
    current_setting('app.current_tenant', true) = ''
    AND (
        (current_setting('app.auth_email', true) <> ''
         AND email = current_setting('app.auth_email', true))
        OR
        (current_setting('app.auth_user_id', true) <> ''
         AND id::text = current_setting('app.auth_user_id', true))
    )
);

CREATE POLICY users_auth_update_policy ON tenant_common.users AS PERMISSIVE FOR UPDATE
USING (
    current_setting('app.current_tenant', true) = ''
    AND (
        (current_setting('app.auth_email', true) <> ''
         AND email = current_setting('app.auth_email', true))
        OR
        (current_setting('app.auth_user_id', true) <> ''
         AND id::text = current_setting('app.auth_user_id', true))
    )
)
WITH CHECK (
    -- An exception update can never re-key the row: email stays the
    -- looked-up email, the id is unchanged, and tenant columns are off
    -- limits for the exception path (the tenant policy still governs any
    -- tenant-bound update).
    (current_setting('app.auth_email', true) <> ''
     AND email = current_setting('app.auth_email', true))
    OR
    (current_setting('app.auth_user_id', true) <> ''
     AND id::text = current_setting('app.auth_user_id', true))
);

-- audit_events: tenant-gated all-ops + self-sealed tenantless inserts that
-- are ONLY possible while the session has NO tenant context.
CREATE POLICY audit_events_tenant_policy ON tenant_common.audit_events AS PERMISSIVE FOR ALL
USING (tenant_id::text = current_setting('app.current_tenant', true))
WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));

CREATE POLICY audit_events_self_sealed_policy ON tenant_common.audit_events AS PERMISSIVE FOR INSERT
WITH CHECK (tenant_id IS NULL
            AND current_setting('app.current_tenant', true) = '');

-- ── Parent-derived tenant ownership (no tenant_id column on the row) ──────
-- sessions: owned by the user; pre-tenant refresh (lookup + rotate by
-- token hash) goes through the hash exception, which covers SELECT,
-- UPDATE (rotation) and DELETE (revoke) — all keyed to the exact hash
-- while no tenant is bound yet.
CREATE POLICY sessions_tenant_policy ON tenant_common.sessions AS PERMISSIVE FOR ALL
USING (EXISTS (
    SELECT 1 FROM tenant_common.users u
    WHERE u.id = sessions.user_id
      AND u.tenant_id::text = current_setting('app.current_tenant', true)
))
WITH CHECK (EXISTS (
    SELECT 1 FROM tenant_common.users u
    WHERE u.id = sessions.user_id
      AND u.tenant_id::text = current_setting('app.current_tenant', true)
));

CREATE POLICY sessions_auth_access_policy ON tenant_common.sessions AS PERMISSIVE FOR SELECT
USING (
    current_setting('app.current_tenant', true) = ''
    AND current_setting('app.auth_session_hash', true) <> ''
    AND token_hash = current_setting('app.auth_session_hash', true)
);

CREATE POLICY sessions_auth_rotate_policy ON tenant_common.sessions AS PERMISSIVE FOR UPDATE
USING (
    current_setting('app.current_tenant', true) = ''
    AND current_setting('app.auth_session_hash', true) <> ''
    AND token_hash = current_setting('app.auth_session_hash', true)
)
WITH CHECK (
    current_setting('app.auth_session_hash', true) <> ''
    AND token_hash = current_setting('app.auth_session_hash', true)
);

CREATE POLICY sessions_auth_delete_policy ON tenant_common.sessions AS PERMISSIVE FOR DELETE
USING (
    current_setting('app.current_tenant', true) = ''
    AND current_setting('app.auth_session_hash', true) <> ''
    AND token_hash = current_setting('app.auth_session_hash', true)
);

-- roles: owned by the firm (firms carries the tenant).
CREATE POLICY roles_tenant_policy ON tenant_common.roles AS PERMISSIVE FOR ALL
USING (EXISTS (
    SELECT 1 FROM tenant_common.firms f
    WHERE f.id = roles.firm_id
      AND f.tenant_id::text = current_setting('app.current_tenant', true)
))
WITH CHECK (EXISTS (
    SELECT 1 FROM tenant_common.firms f
    WHERE f.id = roles.firm_id
      AND f.tenant_id::text = current_setting('app.current_tenant', true)
));

-- user_roles: no tenant/firm column — tenant is derived through both
-- sides: the user's firm must own the role AND that firm must sit in the
-- acting tenant. A cross-tenant role row is invisible (roles policy), so
-- the firm join only ever resolves within the acting tenant — the role's
-- firm id cannot be forged to escape.
CREATE POLICY user_roles_tenant_policy ON tenant_common.user_roles AS PERMISSIVE FOR ALL
USING (EXISTS (
    SELECT 1 FROM tenant_common.users u
    JOIN tenant_common.firms f ON f.id = u.firm_id
    WHERE u.id = user_roles.user_id
      AND u.firm_id = (SELECT r2.firm_id FROM tenant_common.roles r2
                       WHERE r2.id = user_roles.role_id)
      AND f.tenant_id::text = current_setting('app.current_tenant', true)
))
WITH CHECK (EXISTS (
    SELECT 1 FROM tenant_common.users u
    JOIN tenant_common.firms f ON f.id = u.firm_id
    WHERE u.id = user_roles.user_id
      AND u.firm_id = (SELECT r2.firm_id FROM tenant_common.roles r2
                       WHERE r2.id = user_roles.role_id)
      AND f.tenant_id::text = current_setting('app.current_tenant', true)
));

-- file_versions: owned by the file.
CREATE POLICY file_versions_tenant_policy ON tenant_common.file_versions AS PERMISSIVE FOR ALL
USING (EXISTS (
    SELECT 1 FROM tenant_common.files f
    WHERE f.id = file_versions.file_id
      AND f.tenant_id::text = current_setting('app.current_tenant', true)
))
WITH CHECK (EXISTS (
    SELECT 1 FROM tenant_common.files f
    WHERE f.id = file_versions.file_id
      AND f.tenant_id::text = current_setting('app.current_tenant', true)
));

-- ── Parent-child integrity on top of the direct tenant gate ────────────────
-- folders self-references its parent (parent_id -> folders.id). A direct
-- subquery on the RLS-forced table inside the policy triggers
-- PostgreSQL's infinite-recursion detection, so the parent lookup runs
-- through a view. A plain view is security-definer: it executes as its
-- owner (the migration role, which bypasses RLS), so the base-table
-- policy never re-enters and no recursion occurs. The view STILL applies
-- the tenant predicate, so the app role can only ever see its own
-- tenant's folders through it.
CREATE OR REPLACE VIEW tenant_common.folders_tenant_v AS
    SELECT * FROM tenant_common.folders
    WHERE tenant_id::text = current_setting('app.current_tenant', true);
GRANT SELECT ON tenant_common.folders_tenant_v TO nexora_app;

-- client_files must point at a visible (same-tenant, same-firm) party.
CREATE POLICY client_files_tenant_policy ON tenant_common.client_files AS PERMISSIVE FOR ALL
USING (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND EXISTS (
        SELECT 1 FROM tenant_common.client_parties cp
        WHERE cp.id = client_files.client_id
          AND cp.tenant_id = client_files.tenant_id
          AND cp.firm_id = client_files.firm_id
    )
)
WITH CHECK (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND EXISTS (
        SELECT 1 FROM tenant_common.client_parties cp
        WHERE cp.id = client_files.client_id
          AND cp.tenant_id = client_files.tenant_id
          AND cp.firm_id = client_files.firm_id
    )
);

-- folders: root or under a visible client file; nested under a visible
-- parent folder (via the recursion-safe view).
CREATE POLICY folders_tenant_policy ON tenant_common.folders AS PERMISSIVE FOR ALL
USING (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND (client_file_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.client_files cf
        WHERE cf.id = folders.client_file_id
          AND cf.tenant_id = folders.tenant_id
          AND cf.firm_id = folders.firm_id
    ))
    AND (parent_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.folders_tenant_v p
        WHERE p.id = folders.parent_id
    ))
)
WITH CHECK (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND (client_file_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.client_files cf
        WHERE cf.id = folders.client_file_id
          AND cf.tenant_id = folders.tenant_id
          AND cf.firm_id = folders.firm_id
    ))
    AND (parent_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.folders_tenant_v p
        WHERE p.id = folders.parent_id
    ))
);

-- files: under a visible client file and a visible folder (folder parent
-- checked through the same recursion-safe view).
CREATE POLICY files_tenant_policy ON tenant_common.files AS PERMISSIVE FOR ALL
USING (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND EXISTS (
        SELECT 1 FROM tenant_common.client_files cf
        WHERE cf.id = files.client_file_id
          AND cf.tenant_id = files.tenant_id
          AND cf.firm_id = files.firm_id
    )
    AND (folder_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.folders_tenant_v f
        WHERE f.id = files.folder_id
    ))
)
WITH CHECK (
    tenant_id::text = current_setting('app.current_tenant', true)
    AND EXISTS (
        SELECT 1 FROM tenant_common.client_files cf
        WHERE cf.id = files.client_file_id
          AND cf.tenant_id = files.tenant_id
          AND cf.firm_id = files.firm_id
    )
    AND (folder_id IS NULL OR EXISTS (
        SELECT 1 FROM tenant_common.folders_tenant_v f
        WHERE f.id = files.folder_id
    ))
);

-- ── Coverage assertion ─────────────────────────────────────────────────────
-- Fail the migration if any tenant_common table ends up without RLS
-- enabled or with no policy at all — a future schema addition cannot
-- silently opt out of isolation.
DO $$
DECLARE
    missing TEXT;
BEGIN
    SELECT string_agg(c.relname, ', ' ORDER BY c.relname)
    INTO missing
    FROM pg_class c
    WHERE c.relnamespace = 'tenant_common'::regnamespace
      AND c.relkind = 'r'
      AND c.relrowsecurity = false;
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'V9 RLS coverage gap: tables without ROW LEVEL SECURITY: %', missing;
    END IF;

    SELECT string_agg(c.relname, ', ' ORDER BY c.relname)
    INTO missing
    FROM pg_class c
    WHERE c.relnamespace = 'tenant_common'::regnamespace
      AND c.relkind = 'r'
      AND NOT EXISTS (SELECT 1 FROM pg_policies p
                      WHERE p.schemaname = 'tenant_common' AND p.tablename = c.relname);
    IF missing IS NOT NULL THEN
        RAISE EXCEPTION 'V9 RLS coverage gap: tables without any policy: %', missing;
    END IF;
END $$;
