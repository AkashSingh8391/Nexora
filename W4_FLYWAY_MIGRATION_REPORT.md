# WEEK 4 — Flyway Migration Report

**Date:** 2026-12-07 · **Auditor:** QA Week-4 audit (live shared DB: `haawks`, PostgreSQL 18.7)

> **Status addendum (same day, end of audit):** §5's required action **was carried out** — capture-service booted against the shared DB and applied V2–V6 + `flyway_capture_service_history`; the V1 baseline-skip hazard (D-009) was closed by hand-applying V1's DDL (idempotent single transaction, `CREATE TABLE IF NOT EXISTS` + indexes + ENABLE/FORCE RLS + policy + grants). All 8 pipeline tables verified present with RLS enabled/forced. The report body below preserves the *point-in-time findings from audit start* (capture history absent, 8 tables NOT FOUND) as the evidence record.
>
> **Sprint-4-close hardening (D-009, same day):** `DataSourcesConfig.flywayMigrationStrategy` now runs `repair() → migrate() → verifyPipelineTables(jdbc)` — a read-only `information_schema` check that asserts all 8 `tenant_common.document_*` pipeline tables exist and **fails boot with the exact missing list** if a `baseline-on-migrate` baseline skipped a DDL-owning migration on a fresh/foreign deployment. The silent-V1-skip class of failure is now a loud, immediate stop rather than a `relation "…" does not exist` hours later. `@Profile("!test")`; the shared DB state was not mutated (the check is read-only; the 8 tables already exist here, so boot proceeds normally).

## 1. Flyway history tables found in the shared database

| History table | Present | Rows | Service |
|---|---|---|---|
| `public.flyway_core_history` | ✅ | 31 (V1–V31) | core-app |
| `public.flyway_identity_history` | ✅ | 7 | identity-service |
| `public.flyway_capture_service_history` | ❌ **ABSENT** | — | capture-service |

Each service keeps its own history table (`flyway: table:` in each `application.yml`); absence of the capture table means **the capture-service migration set has never been applied to this shared database**.

## 2. Missing pipeline tables (proven, not assumed)

Direct `information_schema` queries against the live DB:

| Table (schema `tenant_common`) | Source migration | Status in live DB |
|---|---|---|
| `document_processing_jobs` | capture V1 | **NOT FOUND** |
| `document_metadata` | capture V2 | **NOT FOUND** |
| `document_classification` | capture V3 | **NOT FOUND** |
| `extraction_results` | capture V4 | **NOT FOUND** |
| `document_confidence_review` (incl. review queue) | capture V5 | **NOT FOUND** |
| `document_corrections`, `document_filing` | capture V6 | **NOT FOUND** |

Reference (present, core-app-owned): `files` (72 rows, RLS enabled+forced, 1 policy), `client_files` (60), `folders` (21), `clients` (36), `audit_events` (2,707 rows, RLS enabled+forced, 2 policies).

## 3. Root cause

- The shared DB was migrated by core-app (V1–V31) and identity-service only.
- capture-service has no running process, container, or scheduled boot against this DB — its pipeline work ran in-memory (H2 test profile) and locally.
- No deploy step has ever invoked capture-service's Flyway against the shared instance.

## 4. The V4 → V5 renumber (Sprint-4 collision fix)

`V4__document_confidence_review.sql` was renumbered to `V5__document_confidence_review.sql` (filing migrations took V6). Consequences:

- **Fresh databases** (like this one, which has no capture history): V1–V6 apply cleanly, out-of-order already enabled in the capture config. No repair needed.
- **Environments where the OLD `V4__document_confidence_review.sql` was already applied:** checksum/version mismatch on the renamed migration. The capture-service `FlywayMigrationStrategy` calls `flyway.repair()` on every non-test boot, so **starting the service once performs the one-time repair automatically** (or run `flyway repair` explicitly).
- Because this shared DB has **zero** capture history rows, none of the renumber hazard applies here — it's a clean first-time apply.

## 5. Required action (blocks Week 4 readiness)

1. Point capture-service at the shared DB (`DB_URL`/`FLYWAY_URL` + `FLYWAY_USER`/`FLYWAY_PASS` for the migrator role) and start it once — or run its `flyway:migrate` target standalone — so `flyway_capture_service_history` + V1–V6 are applied.
2. Verify: the 6 pipeline tables above exist in `tenant_common`, RLS is enabled+forced on each, and DML grants are in place (V6 includes `GRANT` statements for the app role).
3. Until then every capture-service runtime operation (jobs, metadata, classification, review queue, corrections, filing) will fail with `relation "tenant_common.document_*" does not exist` — the unit/integration test suites are green because they run on H2 with `schema-h2.sql`, which is **not** proof of shared-DB readiness (see WEEK 4 test report, strict rule 5/6).

## 6. Verification performed

- JDBC connect as DB owner; `version()`, `current_user` — live server confirmed (auth-stage handshake + successful queries).
- Isolated CRUD + commit/rollback proof in a disposable table `public.w4_qa_crud` (created, mutated, rolled back, re-created, committed, **dropped**) — no application data touched.
- RLS state read from `pg_policies` / `pg_class` for `files` and `audit_events`.
