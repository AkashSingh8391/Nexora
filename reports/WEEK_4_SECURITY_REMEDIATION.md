# Week 4 Security Remediation

**Date:** 2026-12-11 · **Scope:** RBAC fail-closed behavior, firm-level RLS for
client files and capture documents, and runtime DB role separation.

## Findings and fixes

- **Missing RBAC context failed open.** `RBACInterceptor` allowed a protected
  handler when `X-Role-Permissions` was absent. It now treats missing claims as
  an empty permission list, returns 403, and records the denial through the
  audit recorder. `RBACInterceptorTest` covers the missing-claim case.
- **Firm context did not reach PostgreSQL.** `TenantContext` carried the
  verified tenant and firm, but only tenant was pushed into connection GUCs.
  `app.current_firm` is now bound, applied on connection acquisition, and
  reset on close. New restrictive RLS policies require the matching firm for
  clients, client files, folders, files, document captures, categories, and
  the capture/filing tables. The folder view also checks both GUCs.
- **Runtime used PostgreSQL superuser credentials.** The configured remote
  database accepted the existing restricted `haawks_app` credentials; a
  read-only role check returned `rolsuper=false`, `rolbypassrls=false`. The
  local root `.env` now uses `haawks_app` for runtime traffic and keeps Flyway
  on separate migration credentials. No secret values are stored in this
  report.

## Verification

- `./gradlew :services:core-app:test :services:capture-service:test :services:identity-service:test --rerun-tasks` — **BUILD SUCCESSFUL**.
- `TenantPoolIsolationTest` covers firm GUC changes and resets.
- `RBACInterceptorTest` covers 403 plus audit recording when permission
  context is missing.
- The PostgreSQL role check confirmed that `haawks_app` is not a superuser and
  cannot bypass RLS.

## Deployment state

The code, migration files (`core-app` V34 and `capture-service` V11), templates,
and local `.env` are updated. The shared database migrations have **not** been
applied in this audit because existing running services must be rolled out with
the firm-GUC code at the same time; applying the restrictive policies before
that rollout would deny their file access. The security change is therefore
verified in code and role configuration, but needs a coordinated service
restart/deploy to become active on the shared database.
