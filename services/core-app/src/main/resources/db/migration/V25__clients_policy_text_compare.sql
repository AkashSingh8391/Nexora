-- V25: Security-audit ISSUE 2 — align the `clients` tenant policy with V9's
-- fail-safe predicate style.
--
-- Root cause: V21 defined client_tenant_isolation with a hard uuid cast
-- (tenant_id = current_setting('app.current_tenant')::uuid). V9's convention
-- — used by every other tenant table and documented in its header ("comparisons
-- are on ::text, so no cast errors either") — compares as TEXT with the
-- missing_ok flag, so an empty (unbound) tenant GUC fails CLOSED with zero
-- rows instead of a hard SQL error.
--
-- Observed defect (verified against the P1 container as haawks_app):
--   set_config('app.current_tenant','') →
--     SELECT ... FROM tenant_common.clients        → ERROR "invalid input
--     syntax for type uuid: ''" (the hard cast)
--   The same query on client_files ALSO errored: its V21 predicate EXISTS
--   against tenants, so the clients policy's cast fires through the subquery.
--
-- Effect: an unbound request thread whose connection is ever used for a
-- clients/client_files read (pool timing, a deferred cleanup, a mis-bound
-- thread) throws a 500 where it should see zero rows. Nothing is visible in
-- normal operation because JwtContextFilter always binds the tenant before a
-- controller runs — but the fail-closed contract V9 documented is broken for
-- these two tables, and the audit requires it hold.
--
-- Fix: re-issue the policy with V9's text-comparison predicate. No data
-- change, no grant change; the predicate is semantically identical for any
-- valid UUID GUC value. Idempotent (DROP IF EXISTS + CREATE).

DROP POLICY IF EXISTS client_tenant_isolation ON tenant_common.clients;
CREATE POLICY client_tenant_isolation ON tenant_common.clients AS PERMISSIVE FOR ALL
    USING (tenant_id::text = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id::text = current_setting('app.current_tenant', true));
