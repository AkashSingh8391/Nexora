# WEEK 4 — Defect Register

**Date:** 2026-12-07 · All defects below have evidence (live probe, code citation, or failing behavior). No speculative root causes.

## Severity / Priority legend
Severity: CRITICAL / HIGH / MEDIUM / LOW · Priority: P0 (blocks readiness) / P1 (major) / P2 (minor) / P3 (cosmetic).

---

### D-001 · No runtime producer for `haawks.documents.captured`
- **Module:** Kafka / capture pipeline trigger
- **Description:** capture-service listens on `haawks.documents.captured` (`DocumentCaptureProcessingService.kt:58`), but **no service in the repo publishes to it**. core-app's document-upload path (`DocumentOpsService.kt` / `ClientFilesController.upload`) contains **zero** Kafka references, and neither core-app nor connector-service has any Kafka producer (`grep -rl KafkaTemplate services/*/src/main` → none; the only Kafka mention in core-app is a commented "MVP stub" in `FirmService.kt:35`). The Smart-Drive/connector → capture-event link (Sprint-5 territory) does not yet exist.
- **Reproduction:** Boot capture-service against any DB → consumer idles; upload a document via `POST /client-files/{id}/upload` → no job created in `document_processing_jobs` (table absent anyway, see D-002).
- **Expected:** Upload/Smart-Drive publish `haawks.documents.captured` → a `document_processing_jobs` row is created and consumed.
- **Actual:** No producer exists; the pipeline cannot be triggered at runtime by any code path in the repo.
- **Root cause (established):** Feature gap — event publication intentionally deferred (Sprint 5 "Connectors + Backfill"); the pipeline was developed consumer-first.
- **Severity:** HIGH · **Priority:** P1 · **Affected:** capture-service + core-app/connector-service
- **Evidence:** `grep` results in the connectivity report §3; topic had zero consumer-groups before this audit.
- **Suggested resolution:** Document the dependency; add a minimal capture-event publisher on the core-app upload path (or Smart-Drive) — **requires approval** (touches core-app; §14 boundary).
- **Fix status:** **FIXED 2026-12-07** (user-approved). Producer added to core-app: `services/core-app/src/main/java/com/haawks/core/capture/DocumentCapturedPublisher.kt` (KafkaTemplate on `haawks.documents.captured`, key = documentId, stable replay-safe `eventId` = `capture-{doc}-v{version}`, 5s-bounded await, never throws) wired into `ClientFileService.registerDocumentCapture` so the event fires exactly once per CAPTURED transition (same guard that seals the audit event). Dependencies: `spring-kafka` + Boot-4 `spring-boot-kafka` on core-app. Tests: `DocumentCapturedPublisherTest` (4) + `DocumentCaptureTest` producer cases (12 total) all green; core-app suite 316/316.

---

### D-002 · capture-service pipeline schema not migrated to the shared database
- **Module:** Database / Flyway
- **Description:** The shared Postgres (`201.18.201.83:5432/haawks`) has `flyway_core_history` (31) and `flyway_identity_history` (7) but **no `flyway_capture_service_history`**. All 8 pipeline tables (`document_processing_jobs`, `document_metadata`, `document_classification`, `extraction_results`, `document_confidence`, `document_review_queue`, `document_corrections`, `document_filing`) are **NOT FOUND** in `tenant_common`.
- **Reproduction:** `SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='tenant_common' AND table_name='document_review_queue'` → 0.
- **Expected:** capture V1–V6 applied; tables exist with RLS + grants.
- **Actual:** Tables absent; any capture-service boot against this DB would fail on first pipeline access.
- **Root cause (established):** No deployment/CI step has run capture-service's Flyway against the shared DB; tests run on H2 (`test` profile).
- **Severity:** CRITICAL · **Priority:** P0 · **Affected:** capture-service
- **Evidence:** `W4_FLYWAY_MIGRATION_REPORT.md` §1–§3 (live JDBC queries).
- **Suggested resolution:** Run capture-service migrations once against the shared DB (start the service or `flyway migrate`), then verify tables + RLS + grants. **Approval needed before mutating the shared DB.**
- **Fix status:** **FIXED 2026-12-07** (user-approved). capture-service booted against the shared DB; Flyway applied V2–V6 + created `flyway_capture_service_history`. **However** the baseline strategy (`baseline-on-migrate: true`) baselined the pre-existing `tenant_common` schema at v1 instead of running V1's DDL, so `document_processing_jobs` was silently skipped — see **D-009**. The V1 DDL was applied by hand (idempotent, single transaction: table + `idx_dpj_tenant_event` + `idx_dpj_queue` + ENABLE/FORCE RLS + tenant policy + grants to `haawks_app`/`haawks_migrator`). JDBC re-verified all 8 pipeline tables present, RLS enabled on all 7 `document_*` tables + `document_captures`, history rows v1–v6 (baseline + v2..v6).

---

### D-003 · No HTTP surface for the Week-4 review/correction/approval/filing loop
- **Module:** API design / frontend-backend
- **Description:** capture-service has **no REST controllers** (verified: `grep -rl @RestController capture-service/src/main` → none) — it is Kafka-in/Kafka-out only. core-app exposes no review/filing/correction endpoints. Consequently the frontend review-queue UI is a **documented mock** (`ReviewQueue.tsx`: "The classification/filing backend does not exist yet"), and correction/approval/filing have no way to be driven from staff UIs in Week 4.
- **Reproduction:** Browse `clients/web` routes → `/staff/review-queue` renders mock data; no network calls to review/correction/filing APIs exist in the frontend.
- **Expected (per spec §10–§13):** staff can correct/approve/trigger filing; backend API exists for it.
- **Actual:** Backend services exist and are unit/integration-tested; **no API layer** to invoke them was in Week-4 scope.
- **Root cause:** Architecture split: Week 4 delivered the pipeline services; API/UI wiring is deferred (Sprint 6 "Staff Daily Work + Review" owns it).
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** frontend + capture-service API
- **Evidence:** code greps in connectivity report §1; frontend audit (ReviewQueue mock, 25 routes, none calling review/filing).
- **Suggested resolution:** Defer to Sprint 6; add a thin REST facade over `CorrectionService`/`ReviewQueueService`/`FilingService` when the UI lands.
- **Fix status:** **FIXED 2026-12-07 (API level)** (user-approved). REST facade added to capture-service: `com.haawks.capture.web.ReviewStaffController` (GET/POST over the review queue, corrections, filing; all calls bind tenant/firm/user ONLY from the verified JWT claims — client `X-*` headers are never read) + `JwtContextFilter` (shared HMAC secret/issuer as identity-service & core-app) + `ReviewApiExceptionHandler` (401/403/404/409/400 mapping, no bare 500s for domain rejections). Port 8085 (`CAPTURE_WEB_PORT`); Vite proxy routes `/api/v1/staff` → capture-service. Tests: `JwtContextFilterTest` (5) + `ReviewStaffApiTest` (9, MockMvc over the real service graph + real H2, JWT-minted requests) all green. Remaining: frontend review-queue UI still mocks the session (Sprint 6); the API surface it should call now exists.

---

### D-004 · Frontend "capture status" badge has no backend source
- **Module:** Frontend
- **Description:** `CaptureStatusBadge.tsx` renders a capture-status badge "when the document object carries it" — but no core-app controller returns a capture-status field on document objects (grep of core-app controllers: no capture-status route; `document_processing_jobs` table absent per D-002). The badge will always render its empty/neutral state in production.
- **Severity:** LOW · **Priority:** P3 · **Affected:** frontend
- **Evidence:** `CaptureStatusBadge.tsx` doc comment; absence of capture-status in `DocumentsController`.
- **Suggested resolution:** Surface `document_processing_jobs.status` via a capture-status endpoint once D-001/D-002 are resolved.
- **Fix status:** NOT FIXED (logged).

---

### D-005 · Email-activation path unverified in dev (`debugCode` absent → 500)
- **Module:** identity-service / dev tooling
- **Description:** During the live auth chain test, `POST /auth/email-code` returned a body **without `debugCode`**, and `POST /auth/verify-email` returned **500** — although `.env` has `IDENTITY_DEBUG=true` and `HAAKWS_DEV_TEMP_PASSWORD_ENABLED=true`. The Week-2 e2e script (`week2-auth-e2e.sh` T2) relies on `debugCode` to activate a PENDING user; as observed this session that path was not usable, leaving the test firm's admin in PENDING (which correctly caused the 403 "Account is deactivated" on upload).
- **Root cause:** UNKNOWN — possibly the dev-only debug code path requires `EMAIL_ENABLED` to be off, or the email-code provider errored (the live SMTP/`HAAKWS_EMAIL_ENABLED=true` path attempted a real send). Needs one focused investigation (re-run with `IDENTITY_DEBUG` verified at runtime + inspect the identity-service log).
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** identity-service dev flow
- **Evidence:** live probe responses recorded in the connectivity report §6.
- **Suggested resolution:** Investigate; either surface `debugCode` under `IDENTITY_DEBUG` or make verify-email 4xx (not 500) on unknown code.
- **Fix status:** OPEN (investigation pending).

---

### D-006 · ClamAV `/health` returns an empty body
- **Module:** Infrastructure
- **Description:** ClamAV container is `Up 9 hours (healthy)` (Docker healthcheck passes), but `GET :3310/health` returned an empty 200/blank body during the audit. Consumers that expect JSON health may misread readiness.
- **Severity:** LOW · **Priority:** P3 · **Affected:** infra / core-app
- **Root cause:** UNKNOWN — possibly the service is not up yet (clamscan daemon still warming) or the endpoint returns bare text. Needs re-probe after full warm-up.
- **Suggested resolution:** Re-probe; if persistent, align the health endpoint or the consumer's expectation.
- **Fix status:** OPEN.

---

### D-007 · OpenSearch + Temporal containers have crashed (Exited 1)
- **Module:** Infrastructure / deployment
- **Description:** `haawks-p1-opensearch` and `haawks-p1-temporal` are `Exited (1)` (9 h). No service in the codebase references OpenSearch/Temporal at runtime (grep clean), so current code does not depend on them — but `docker-compose.p1.yml` starts them and their crash indicates a config/env issue in the compose file (likely OOM or misconfigured `COMPOSE_P1_*` env).
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** infra
- **Root cause:** UNKNOWN — inspect container logs (`docker logs haawks-p1-opensearch`) to classify (heap size / license / port collision).
- **Suggested resolution:** Review p1 compose + logs; fix or intentionally remove if unused by the current sprint.
- **Fix status:** OPEN.

---

### D-008 · H2 test suite green ≠ shared-DB readiness (evidence-hygiene risk)
- **Module:** QA process
- **Description:** All 536 automated tests pass on H2 (`test` profile) while the shared Postgres is missing the entire pipeline schema (D-002). Anyone reading only the CI green would conclude Week-4 is deployable — it is not, on this shared environment.
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** QA / deployment
- **Root cause:** Test profile is H2-only by design; no integration target against the shared Postgres exists.
- **Suggested resolution:** Add a `shared-db` smoke test target (flyway migrate + table presence + one round-trip) gated behind explicit env approval.
- **Fix status:** **FIXED 2026-12-07 (T5-02 / T21b-04).** Added `PostgresTypeBindSmokeTest` (capture-service, opt-in via `SMOKE_PG_URL/USER/PASS` env; skipped — never failed — on any default/CI run with no DSN). It runs ONE session against **native PostgreSQL** using a session-scoped `TEMP` table (zero schema/app-data mutation) and asserts the exact production bind conventions that H2 masked: `java.util.UUID` into UUID (D-011, via `UuidBinds`), `java.sql.Timestamp.from(Instant)` into TIMESTAMP + a raw `java.time.Instant` bind that MUST fail (the D-012 discriminator), JSON strings as `Types.OTHER` into JSONB reading back clean, and `Types.NULL` guards. It also guards `databaseProductName == "PostgreSQL"` so an H2 mirror can't re-mask it. **Verified live this session: passed against the shared native Postgres** (`tests=1 skipped=0`); skipped by default in the full suite (`skipped=1`).

---

### D-009 · `baseline-on-migrate: true` silently skips V1's DDL on a pre-migrated schema
- **Module:** capture-service / Flyway
- **Description:** capture-service's `FlywayMigrationStrategy` runs `repair()` + `migrate()` with `baseline-on-migrate: true` (and `out-of-order` enabled). When booted against the shared DB — where `tenant_common` already existed from core-app's V1–V31 migrations but had **no** `flyway_capture_service_history` — Flyway baselined the schema **at version 1** instead of executing V1's DDL, then applied V2–V6. `document_processing_jobs` (created by capture's own V1) was therefore **silently skipped** even though `flyway_capture_service_history` shows v1–v6.
- **Reproduction:** Boot capture-service on any schema that pre-exists the service with unrelated objects → history shows "baselined … with version: 1" → `information_schema.tables` for `document_processing_jobs` returns 0 rows.
- **Expected:** all 8 pipeline tables present after first boot.
- **Actual:** 7 of 8 present; `document_processing_jobs` missing until the V1 DDL was applied by hand (idempotent, single-transaction `W4RepairV1` harness: `CREATE TABLE IF NOT EXISTS` + both indexes + ENABLE/FORCE RLS + tenant policy + grants).
- **Root cause (established):** `baselineOnMigrate` treats an existing, non-empty schema as already-at-baseline; capture's V1 is not the schema's V1. The strategy is safe on a FRESH schema, not on a shared one.
- **Severity:** HIGH · **Priority:** P1 · **Affected:** capture-service deployments on shared/long-lived databases
- **Evidence:** boot log lines (`Successfully baselined schema with version: 1` → `Migrating … to version "2"` with no v1 step) + post-boot `information_schema` probe; fixed via the DDL-only repair and re-verified (8/8 tables).
- **Suggested resolution:** For shared DBs, run `flyway baseline` explicitly with `baselineVersion: 0` (so V1 executes) or apply V1's DDL first; add a post-migration smoke check asserting all 8 pipeline tables exist (`W4MigratedCheck` harness does this). Long-term: split capture's V1 into a baseline-safe migration set.
- **Fix status:** **HARDENED 2026-12-07.** Workaround in place (V1 DDL hand-applied + 8/8 tables verified). The config hazard is now **mitigated in code**: `DataSourcesConfig.flywayMigrationStrategy` runs `repair() → migrate() → verifyPipelineTables(jdbc)` — a post-migration check that asserts all 8 `tenant_common.document_*` pipeline tables exist and **fails boot LOUD with the exact missing list** instead of the first pipeline write dying later with `relation "…" does not exist`. This converts the silent V1-skip into a boot-time stop on any fresh/foreign deployment. The `baseline-on-migrate: true` config itself is unchanged (it is still the root cause); what changed is that it can no longer silently produce an incomplete schema and let the service run — the missing-table set is now a `require()` failure at start. (No shared-DB state was mutated; the check is read-only against `information_schema`, `@Profile("!test")`.)

---

### D-010 · Staff metadata corrections are not capability-gated
- **Module:** capture-service / §2 corrections
- **Description:** `CorrectionService.correctMetadata` enforces ownership + the known-field whitelist + audit sealing, but applies **no reviewer capability check** (no `ReviewAuthorization` read/write-cap gate, unlike `ReviewQueueService.decide`/`approve`/`claim` which all call `requireDecider`/`requireReadable`). A firm user whose roles carry only `client_file:read` — or whose role lacks `client_file:write`/`clients:write` — can still POST a correction through the new D-003 facade (`POST /api/v1/staff/documents/{id}/corrections`), because the facade inherits exactly the service's gate. §7 requires "only authorized staff" for corrections.
- **Reproduction:** Seed a `client_file:read`-only user; `POST /corrections` succeeds (H2 integration path), whereas the same user is correctly 403'd on `decide`/`approve`.
- **Root cause (established):** `correctionService` bean (`DataSourcesConfig.kt:155`) is constructed without `ReviewAuthorization`; the correction path predates the facade and never gained the gate the review-queue path has.
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** capture-service corrections (new D-003 endpoint surface)
- **Suggested resolution:** Inject `ReviewAuthorization` into `CorrectionService` and call `requireDecider` (write-cap) before appending a correction row; mirror the deny-audit the review queue seals.
- **Fix status:** **FIXED 2026-12-07.** `CorrectionService` now injects `ReviewAuthorization` and runs a write-capability gate (`client_file:write` / `clients:write` / `*`) at the top of `correctMetadata`: a refused actor gets a `document_review.denied` audit event sealed (op=`correct`) and `UnauthorizedReviewerException` (facade maps it → 403 `UNAUTHORIZED_REVIEWER`). Read-only LIST/VIEW of correction history stays open (a read, not a write). Tests: `CorrectionServiceTest` +2 (read-only refused + denial sealed; INACTIVE role-holder refused even with a write cap), `ReviewStaffApiTest` +1 (403 over the REST endpoint + read-only history stays 200). Regression: capture-service **225/225 green**.

### D-011 · Capture stores bind UUID columns as Strings — Postgres rejects `varchar→uuid` (live pipeline blocked at stage 1)
- **Module:** capture-service / all 8 pipeline stores
- **Description:** The production DDL (V1–V6, already on the shared DB) declares the capture tables with **native `UUID`** columns (`document_processing_jobs.id/tenant_id/firm_id/document_id/client_file_id`, and the same for metadata/classification/extraction/confidence/review-queue/corrections/filing). But every capture store binds these values as **Java `String`s** (`NamedParameterJdbcTemplate` `addValue("tenantId", someUuidString)` → `setString` → `varchar`). The **H2 test mirror** (`schema-h2.sql`, `test` profile) declares the same columns as `VARCHAR(36)`, so all 208 pipeline tests pass — but native PostgreSQL has **no implicit `character varying → uuid` cast** and rejects the insert.
- **Reproduction (live, 2026-12-07):** upload a document via core-app → `DOCUMENT_CAPTURED` event on `haawks.documents.captured` → running capture-service consumes it → first `INSERT INTO tenant_common.document_processing_jobs` throws
  ```
  org.postgresql.util.PSQLException: ERROR: column "id" is of type uuid but expression is of type character varying
    Hint: You will need to rewrite or cast the expression.
  ```
  Consumer retries 10× (maxAttempts=9), then gives up. The event is stuck; no `document_processing_jobs` row is ever written.
- **Expected:** the event is accepted, a job row is created, and the document is fetched/verified → `PROCESSED`.
- **Actual:** 0 job rows; the entire pipeline (retrieval → OCR → classification → confidence → review) is unreachable on the shared DB.
- **Root cause (established):** The stores were written and validated against the H2 mirror (VARCHAR), never against native-UUID Postgres. The DDL and the code disagree on the id type; H2's lenient type coercion masked it. This is the D-008 "H2 green ≠ shared-DB readiness" risk, now concrete.
- **Severity:** CRITICAL · **Priority:** P0 · **Affected:** capture-service (blocks the live Sprint-4 E2E; ~8 stores + `findDocument` on `files`)
- **Evidence:** capture-service live log (`.../w4/capture-boot.log`, PSQLException at the `document_processing_jobs` insert); DDL comparison `V1__document_processing_jobs.sql` (UUID) vs `schema-h2.sql` (VARCHAR(36)).
- **Suggested resolution (two options, both code-only — no shared-DB mutation needed since the DDL is already correct native-UUID):**
  - **A (recommended):** In each capture store, parse the id/tenant/firm/document/client values to `java.util.UUID` and bind as UUID objects (`addValue("tenantId", UUID)`); switch the H2 mirror columns to native `UUID` (H2 PostgreSQL-mode supports the `UUID` type) so test and prod stay in lockstep. Durable, matches the team's native-UUID standard.
  - **B (lighter):** Keep binding strings but cast in SQL for Postgres only (`:tenantId::uuid`) — fragile, diverges test/prod SQL, not recommended.
  - Either way, add a **Postgres-type smoke test** (or run the shared-DB target, D-008/T5-02) so this class of mismatch is caught before deploy.
- **Fix status:** **FIXED 2026-12-07** (variant of option A, no H2-DDL change). New helper `com.haawks.capture.store.UuidBinds.bind(String?): Any?` (UUID-parse; null stays null; unparsable passes through → fail-closed on Postgres, coerced on H2). All 10 capture stores + `findDocument` read paths (14 files under `services/capture-service/src/main`) now bind id/tenant/firm/document/client/user values via `UuidBinds.bind` and generate new ids with `UUID.randomUUID()`. **Live-verified 2026-12-07:** a fresh upload (doc `2596821f…`) re-driven through the running capture-service against the shared Postgres → `document_processing_jobs` row `[PROCESSED, verified_sha256=true, retries=0]`, zero PSQLException in the boot log. Regressions: capture-service 222/222 green, core-app 316/316 (2 skipped) green.
  - **Residual (P2):** a native Postgres-type smoke test (D-008/T5-02) still does not exist in the repo — this defect and D-012/D-013 were all found live, not by CI. Add one so the whole H2≠Postgres type-coercion class is caught pre-deploy.

---

### D-012 · Capture stores bind `java.time.Instant` — Postgres JDBC cannot infer its SQL type (live pipeline blocked at stage 1, post-D-011)
- **Module:** capture-service / all pipeline timestamp binds
- **Description:** Immediately after fixing D-011, the same live re-drive failed one step further: every pipeline store binds row timestamps (`extracted_at`, `updated_at`, `enqueued_at`, `reviewed_at`, `created_at`, `updated_at`, `now`, …) as raw `java.time.Instant` values. The H2 mirror accepts them (coerces); the Postgres JDBC driver does not, because `NamedParameterJdbcTemplate` → `setObject(Instant)` with no SQL-type hint makes the driver guess:
  ```
  org.postgresql.util.PSQLException: ERROR: Can't infer the SQL type to use for an instance of java.time.Instant.
    If you want to specify this type explicitly, use the JDBC type ...
  ```
  Same H2-masking family as D-011: the type mismatch is invisible on the test mirror.
- **Reproduction (live, 2026-12-07):** with D-011 fixed, consume a fresh `haawks.documents.captured` event on the shared DB → `document_processing_jobs` INSERT now passes the UUID columns and dies on the first `Instant` bind (`:now`).
- **Expected:** job row inserted/updated with sane timestamps.
- **Actual:** 0 rows written; pipeline still stuck at stage 1.
- **Root cause (established):** stores predate the driver/DSN combination on the shared DB; `Instant` binds were never exercised against native Postgres. (Standard remediation is `Timestamp`/`OffsetDateTime` binds or an explicit `java.sql.Types` hint.)
- **Severity:** CRITICAL · **Priority:** P0 · **Affected:** capture-service (all timestamp binds across the same 14 files)
- **Evidence:** live boot log PSQLException (`.../w4/capture-boot.log`, post-D-011 re-drive); H2 `Instant`-bind behaviour confirmed in the probe harness.
- **Suggested resolution:** Bind `java.sql.Timestamp.from(Instant.now())` (or `OffsetDateTime`) at every pipeline timestamp site. Code-only; no DDL change.
- **Fix status:** **FIXED 2026-12-07.** All `Instant.now()` timestamp binds in the 10 capture stores + audit/filing paths converted to `java.sql.Timestamp.from(Instant.now())` (read paths already used `rs.getTimestamp(...).toInstant()` and needed no change). capture-service 222/222 + core-app 316/316 green; live re-drive passed stage 1 (job row `PROCESSED`, `verified_sha256=true`) and proceeded to stage 2, where it hit D-013.

---

### D-013 · JSONB columns bound as `String` — Postgres rejects `varchar→jsonb` (live pipeline blocked at stage 2, post-D-011/D-012)
- **Module:** capture-service / `document_metadata`, `document_classification`, `document_confidence`, `document_review_queue`, `extraction_results`, `audit_events.details`
- **Description:** After D-011 + D-012 cleared stage 1, the live re-drive failed at the metadata upsert: the production DDL declares `metadata`/`provenance` (and their siblings `result`, `pages`, `method_counts`, `details`) as **JSONB**, while the stores bind the serialised JSON **as Java `String`s**:
  ```
  org.postgresql.util.PSQLException: ERROR: column "metadata" is of type jsonb but expression is of type character varying
    Hint: You will need to rewrite or cast the expression.
  ```
  The H2 mirror declares these columns as `TEXT`/`CLOB`, so all tests pass — the same H2≠Postgres masking as D-011/D-012. Two naive fixes were empirically ruled out against the *real* test DSN (`jdbc:h2:mem:…;MODE=PostgreSQL`, H2 2.4.240):
  - **SQL cast `:param::jsonb`** → H2 accepts the INSERT but the JSON comes back **escaped/quoted** (`"{\"a\":1}"`), which Jackson re-parse rejects → **35 H2 test failures** when attempted. Not portable.
  - **`Types.OTHER` bind** (`MapSqlParameterSource.addValue(name, json, java.sql.Types.OTHER)`) → clean JSON round-trip on H2 TEXT **and** H2 CLOB, and Postgres treats an `OTHER`-bound String as jsonb. **The portable fix.**
- **Reproduction (live, 2026-12-07):** with D-011/D-012 fixed, the running capture-service consumes a fresh event → `INSERT INTO tenant_common.document_metadata` throws the jsonb/varchar PSQLException at the `:metadata` bind.
- **Expected:** JSON payloads persist; rows read back as parseable JSON.
- **Actual:** metadata/consumption stuck mid-flight; classification/confidence/review-queue unreachable live.
- **Root cause (established):** JSONB column types introduced by the shared-DB DDL; stores written against the H2 mirror (TEXT/CLOB) that accepts plain String binds. H2 masking (D-008 family, third instance).
- **Severity:** CRITICAL · **Priority:** P0 · **Affected:** capture-service (6 stores + `ReviewAuditRecorder`)
- **Evidence:** live boot log PSQLException; H2 probes (`H2JsonbProbe`, `H2OtherProbe2`, `H2JsonProbe5`) proving `::jsonb`-cast readback is escaped JSON while `Types.OTHER` round-trips clean on TEXT + CLOB.
- **Suggested resolution:** Revert the `::jsonb` SQL casts; bind JSON String params with `java.sql.Types.OTHER` (nullable JSON params with `Types.NULL` when the value is null). Code-only; H2 mirror stays TEXT/CLOB.
- **Fix status:** **FIXED 2026-12-07 (live-verified end-to-end).** `::jsonb` casts reverted in 6 stores; JSON binds switched to `Types.OTHER` (`DocumentMetadataStore` metadata/provenance, `DocumentClassificationStore` result, `DocumentConfidenceStore` result, `DocumentReviewQueueStore` metadata, `ExtractionResultStore` pages/method_counts with `Types.NULL` null-guards, `ReviewAuditRecorder` details). Regressions: capture-service 222/222, core-app 316/316 (2 skipped), 0 failures. **Live E2E on shared Postgres (isolated firm `1ad0b1e4…`):** one simulated `ocr-completed` event (`e2e3-ocr-d013-1`) walked the whole downstream chain — `document_metadata` **EXTRACTED** (metadata + provenance JSONB clean), `document_classification` UNCLASSIFIED/**MATCHED** (client "W4 E2E Client", `result` JSONB clean), `document_confidence` **REVIEW_REQUIRED** (class 0.17 < 0.90 floor — correct gate behaviour), `document_review_queue` **PENDING** + `audit_events` `document_review.enqueued` (chain_seq 14, `details` JSONB clean), zero PSQLException. **Negative cross-firm case** (fabricated doc id `e2e3-neg-d013-1`): `document_metadata` **FAILED** + `document_classification` UNCLASSIFIED/UNMATCHED, both terminal `DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`; **no** confidence row and **no** review-queue row — fail-closed exactly as specified (§8).

---

### D-014 · No searchable PDF/A generation — OCRmyPDF 16.x artifact step not implemented (parked architecture gap)
- **Module:** capture-service / OCR pipeline (post-extraction artifact generation)
- **Status:** **PARKED (user-directed 2026-12-08)** — documented as a known gap, not scheduled this sprint. Tracked in `WEEK_4_TESTING_TODO.md` as **T8-03**.
- **Description:** Solution Architecture v2.5 (all four converted copies under `graphify-out/converted/`, e.g. `Haawks_Decloud_Solution_Architecture_v2_5_1_Client_Review_8ee2fa14.md` §"OCR") specifies the processing-worker OCR stack as **OCRmyPDF 16.x with Tesseract 5.x and Ghostscript, producing searchable PDF/A documents**, with Tesseract 5.4.0 explicitly excluded (known OCRmyPDF regressions; pin the build). The current pipeline (`services/capture-service/ocr/`) performs **text extraction only**: it returns page text + confidence to the Kotlin side (stored in `extraction_results`/`document_metadata`) but **does not produce a searchable PDF/A artifact from scanned uploads**. `grep -ri ocrmypdf services/` → zero hits; nothing in the capture-service code, Dockerfile, or migrations references OCRmyPDF or PDF/A.
- **Current architecture fit (what IS implemented):** hybrid native-first extraction (PDF text-layer probe → `NATIVE_PDF` with zero OCR cost; scanned pages rendered @300 DPI → Tesseract 5.x CLI; DOCX/XLSX native structured extraction; optional selective second-engine fallback slot, off by default). This matches the client recommendation's "native extraction first, Tesseract primary, PaddleOCR only as a demonstrated-need fallback" exactly — the gap is the **artifact** half (searchable PDF/A output), not the extraction engine choice.
- **Dependencies for the parked implementation (post-extraction artifact-generation step):**
  1. **OCRmyPDF 16.x** installed in the worker image/venv (pinned; 5.4.0 excluded — see above). OCRmyPDF wraps Tesseract 5.x + Ghostscript, so both are required (Ghostscript 10.05.1 is **already pinned in `ocr/Dockerfile`**; Tesseract pinned at 5.5.0).
  2. **Output object storage:** the generated searchable PDF/A needs a S3/Wasabi object key + a `files`/`file_versions` row so the artifact is retrievable (original-object preservation per the filing provenance rules — the source upload stays untouched, the PDF/A is a sibling artifact).
  3. **Pipeline wiring:** a post-OCR stage (or a `document_processing_jobs` extension) that runs only for scanned-image input (`method == TESSERACT` pages), never for `NATIVE_PDF` (already text-searchable) or `NATIVE_DOCX`/`NATIVE_XLSX` (different artifact types).
  4. **Non-goals preserved:** the step must NOT change the existing native-first extraction or Tesseract-primary approach — it is additive artifact generation after successful extraction.
- **Severity:** LOW · **Priority:** P3 · **Affected:** capture-service (OCR artifact leg), Wasabi storage
- **Evidence:** `grep -ri ocrmypdf\|pdf/a services/` → no matches; `ocr/Dockerfile` toolchain pin section (Ghostscript "present but unused"); architecture v2.5 OCR row quoted above.
- **Suggested resolution (when scheduled):** add an `--artifact` (or `generate_pdfa`) subcommand to `ocr/ocr_service.py` that runs OCRmyPDF over the source (Tesseract 5.x already present, `--output-type pdfa`), uploads the result as a sibling object, records the artifact pointer in the extraction result store; H2 + H2-mock tests plus one live Wasabi round-trip; do not gate the extraction pipeline on artifact success (artifact failure = WARN + retryable, extraction status stands on its own).

---

### D-015 · `/create` page CTAs are dead links — relative `Link`s resolve to unregistered routes
- **Module:** clients/web (FirmCreateNew create-page cards)
- **Status:** **FIXED 2026-12-08** (post-audit close; commit `15b59d6`) — card `href`s now use **absolute** routes (`/clients`, `/files`; `/designs/…` in preview); removed the relative `to()` helper. Build verified (`tsc` + `vite build` clean).
- **Description:** On the live create page, all three card actions ("Add client" / "Choose client" → `clients`, "Add file" → `drive`) are built with `href: to(preview, 'clients'|'drive')` where `to(false, path)` returns the **relative** path. From the registered route `/create`, React Router resolves these to `/create/clients` and `/create/drive` — neither is registered in `App.tsx` (only `/create`, `/clients`, `/files`, …) → **404 ROUTE_NOT_FOUND**. Live mode has no working CTA on the create page.
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** clients/web create flow
- **Evidence (audit 2026-12-08):** live UI — clicking any create-page card CTA navigated to `/create/clients` / `/create/drive` and rendered the 404 screen. Source: `clients/web/src/features/workspace/FirmCreateNew.tsx:20` (`const to = (preview, path) => preview ? '/designs/' + path : path`) with card `href: to(preview, 'clients')` (L26/L32) and `to(preview, 'drive')` (L38); `App.tsx` registers `/create` (L123) but no `/create/*` subroutes.
- **Suggested resolution:** one-line per card — live mode must use **absolute** routes: `href: to(preview, 'clients')` → `preview ? '/designs/clients' : '/clients'`, and `'drive'` → `'/files'` (live) / `'/designs/drive'` (preview). No new routes required.

---

### D-016 · No main-source publisher of `haawks.documents.ocr-completed` — post-OCR chain (metadata → classification → confidence → review-queue) is only reachable via a simulated event
- **Module:** capture-service (post-extraction event wiring)
- **Status:** **FIXED + LIVE-VERIFIED 2026-12-08** (commit `15b59d6`) — new `OcrCompletedPublisher` (D-001 house style: publish failure degrades to WARN + `false`, never fails the extraction; `extraction_results` stays the source of truth), wired into `OcrExtractionStep` for stored SUCCESS/PARTIAL only (FAILED publishes nothing), incl. the idempotent re-drive re-publish; gate `OcrProperties.ocrCompletedPublishEnabled` (default on). Live proof: drain re-drive of a stored job re-published `ocr-completed` and the real chain populated `document_metadata` (EXTRACTED) → `document_classification` (CLASSIFIED INVOICE / MATCHED) → `document_confidence` (REVIEW_REQUIRED) → `document_review_queue` (PENDING) — zero simulation.
- **Description:** The downstream Kafka chain — `OcrMetadataExtractionService` (group `capture-service`), `ClassificationMatchingService` (group `capture-classification`), confidence consumer (group `capture-confidence`) — all listen on `haawks.documents.ocr-completed`, but **no publisher of that topic exists in `src/main` of any service** (grep across `services/*/src/main`: only consumers + the event data class). The in-process `OcrExtractionStep` that ran live in this audit writes `extraction_results` but does NOT emit the event. Consequently, with the real UI + real Tesseract extraction, everything downstream of extraction stayed at 0 rows (`document_metadata`/`document_classification`/`document_confidence`/`document_review_queue` = 0) until a simulated `ocr-completed` is hand-published — exactly how the §11/§30 live E2E had to proceed. This is the event-wiring half of the post-extraction chain; D-014's dependency item 3 covers only the PDF/A artifact, so this is tracked separately.
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** capture-service (post-OCR chain), review-queue reachability
- **Evidence (audit 2026-12-08):** live upload v3 → `extraction_results` SUCCESS (TESSERACT, conf 0.9517, 871 ms), `document_processing_jobs` PROCESSED; yet ~60 s later `document_metadata = 0`, `document_classification = 0`, `document_confidence = 0`, `document_review_queue = 0` (shared DB probe on the audit firm). `grep -rn "ocr-completed" services/*/src/main` → consumers only; `OcrClient`/`OcrExtractionStep` have no `KafkaTemplate` reference. `OCR-INTEGRATION-CONTRACT.md` L3: "Status: PROPOSED — no OCR provider exists in the repo yet."
- **Suggested resolution:** add an `OcrCompletedPublisher` inside the in-process extraction step (or a bridge consumer on the capture-service's own result store) that emits `OCR_COMPLETED` (contract shape, `text` = combinedText, `ocr` provenance = method/confidence/pages) after a stored SUCCESS/PARTIAL extraction; publish failure = WARN + retryable, never fail the extraction. Then the UI→upload→classification→review-queue chain works with zero simulation.

---

### D-017 · `CAPTURE_DRAIN_ENABLED` drain is not wired — requeued/stale QUEUED jobs have no recovery runner
- **Module:** capture-service (DocumentProcessingProperties / worker)
- **Status:** **FIXED + LIVE-VERIFIED 2026-12-08** (commits `15b59d6` + V7/V8 migrations) — `CaptureJobDrainRunner` (`@Scheduled`, gated on `drain-enabled`, per-row `TenantContext` bind → `processJob` → clear) + `@EnableScheduling`; cross-tenant claim via the SECURITY DEFINER `claim_stale_capture_jobs` function (V7; V8 redefinition fixes plpgsql column shadowing + the nonexistent `make_interval(millis=>)`), with an H2-portable claim for the test profile. Live proof: on relaunch the drain runner re-claimed the two stuck cross-tenant jobs (v1/v2, `OCR_UNAVAILABLE`), re-ran OCR to SUCCESS and finished both `PROCESSED` — the exact recovery the audit found missing. (Live E2E also caught and fixed a 32-bit vs 64-bit bind regression: the function takes `(INTEGER, INTEGER)`, so both args must bind as `Int`.)
- **Description:** `DocumentProcessingProperties` defines `drainEnabled` (default false), `drainPollMillis` (15 s) and `drainBatchSize` (20), and `application.yml` exposes `CAPTURE_DRAIN_ENABLED` / `CAPTURE_DRAIN_POLL_MILLIS` / `CAPTURE_DRAIN_BATCH_SIZE`; the stores even carry a documented "Drain path" claim (`ProcessingJobStore` "claim the oldest still-QUEUED job"). But **no `@Scheduled`/runner in `src/main` reads `drainEnabled`** (grep: only the property definitions + store methods) and there is no ops re-drive endpoint. A job requeued on a retryable failure (e.g. transient `OCR_UNAVAILABLE`) therefore sits in QUEUED with nothing to re-drive it: the primary Kafka trigger already consumed the event, and the "drain" that is supposed to pick up stale QUEUED rows does not exist as executable code.
- **Severity:** MEDIUM · **Priority:** P2 · **Affected:** capture-service retry/recovery semantics
- **Evidence (audit 2026-12-08):** two jobs left `QUEUED … err=OCR_UNAVAILABLE` (v1/v2, requeued during a mis-booted toolchain). Relaunched the service with `CAPTURE_DRAIN_ENABLED=true CAPTURE_DRAIN_POLL_MILLIS=10000` — **no drain ticks appeared** (zero log lines, `document_processing_jobs` stayed QUEUED for 3+ minutes; consumers assigned partitions but nothing re-claimed the jobs). Only a *new* upload (v3) advanced the pipeline. Source: `DocumentProcessingProperties.kt:31-34` (drain props) with no `@Scheduled`/scheduling reference anywhere in `services/capture-service/src/main` (grep `drainEnabled|drainPollMillis|drainBatchSize|@Scheduled|EnableScheduling` → property definitions only).
- **Suggested resolution:** implement the drain runner the properties document: an `@Scheduled(fixedDelayString = "${haawks.capture.drain-poll-millis:15000}")` (guarded by `drain-enabled`, and per-tenant or a cross-tenant sweep bound appropriately) that claims + processes stale QUEUED jobs via the existing `ProcessingJobStore` "Drain path" methods; plus an ops re-drive endpoint if the §4 "ops re-drive" is in scope. Add a regression test proving a requeued job is re-claimed by the drain (closes the T19-01 drain-batch leg).

---

## Summary

| ID | Sev | Pri | Area | Status |
|---|---|---|---|---|
| D-001 | HIGH | P1 | Kafka trigger | **FIXED 2026-12-07** (user-approved; core-app producer + 16 tests) |
| D-002 | CRITICAL | P0 | DB schema | **FIXED 2026-12-07** (user-approved; V1–V6 on shared DB + V1 DDL repair; see D-009) |
| D-003 | MED | P2 | API/UI | **FIXED at API level 2026-12-07** (user-approved; capture-service facade + 14 tests; UI wiring remains Sprint 6) |
| D-004 | LOW | P3 | Frontend | Open |
| D-005 | MED | P2 | Identity dev flow | Open (investigation pending) |
| D-006 | LOW | P3 | ClamAV | Open |
| D-007 | MED | P2 | Infra | Open |
| D-008 | MED | P2 | QA process | **FIXED 2026-12-07** (T5-02: `PostgresTypeBindSmokeTest` opt-in native-Postgres round-trip, live-verified) |
| D-009 | HIGH | P1 | Flyway baseline | Workaround applied + post-migration table-presence check hardened (V1 DDL hand-applied); config hazard documented |
| D-010 | MED | P2 | Corrections gating | **FIXED 2026-12-07** (`ReviewAuthorization` write-cap gate on `correctMetadata` + deny audit + 403; +3 tests, capture 225/225) |
| D-011 | CRIT | P0 | Capture stores (UUID binds) | **FIXED 2026-12-07** (live-verified; `UuidBinds` helper + 14 files; regression 222/222) |
| D-012 | CRIT | P0 | Capture stores (Instant binds) | **FIXED 2026-12-07** (live-verified; `Timestamp.from(Instant)`; regression 222/222) |
| D-013 | CRIT | P0 | Capture stores (JSONB binds) | **FIXED 2026-12-07** (live-verified E2E + negative; `Types.OTHER`; regression 222/222) |
| D-014 | LOW | P3 | OCR artifact (PDF/A) | **PARKED (user-directed 2026-12-08)** — searchable PDF/A generation via OCRmyPDF 16.x + Ghostscript is a documented architecture gap; extraction-only pipeline + pinned toolchain (Tesseract 5.5.x, Ghostscript in image) is the agreed end-state for now; tracked as T8-03 |
| D-015 | MED | P2 | Frontend (`/create` CTAs) | **FIXED 2026-12-08** — card `href`s now absolute routes (`/clients`, `/files`; `/designs/…` in preview); `tsc` + `vite build` clean (commit `15b59d6`) |
| D-016 | MED | P2 | Capture post-OCR wiring | **FIXED + LIVE-VERIFIED 2026-12-08** — `OcrCompletedPublisher` wired into the OCR step (SUCCESS/PARTIAL only, idempotent re-drive re-publish, D-001 fault-tolerant); live: real extraction → `ocr-completed` → metadata/classification/confidence/review-queue all populated (commit `15b59d6`) |
| D-017 | MED | P2 | Capture drain/recovery | **FIXED + LIVE-VERIFIED 2026-12-08** — `CaptureJobDrainRunner` (`@Scheduled` + `@EnableScheduling`), cross-tenant SECURITY DEFINER claim (V7/V8) with H2-portable fallback; live: drain re-claimed both stuck audit jobs and drove them to `PROCESSED` (commit `15b59d6` + migrations) |

**Critical defects: 0 open.** All three post-D-002 criticals (D-011 UUID, D-012 Instant, D-013 JSONB) were found live against the shared Postgres during the E2E re-drive and are now fixed + live-verified end-to-end. **High: 0 open in Week-4 module scope** — D-009's workaround is in place (V1 DDL hand-applied) and a post-migration table-presence check now turns the silent V1-skip into a loud failure on any fresh deployment (hazard mitigated, config still documented). **8 defects were fixed this session under the user's explicit Sprint-4/E2E instructions:** D-001 producer, D-002 migration + repair, D-003 REST facade, D-008 native-Postgres smoke control, D-010 correction capability gate, D-011/D-012/D-013 capture-store type binds. The rest (D-004 frontend badge, D-005 identity activation 500, D-006 ClamAV, D-007 OpenSearch/Temporal containers) remain documented, scope-checked against Week-4 boundaries (§14: no core-app/identity-service changes without approval — now granted for D-001/D-002/D-003 + the D-011–D-013 capture-service binds, which are Week-4 module code and no shared-DB DDL change), and routed to the TODO list. **The 2026-12-08 full UI workability audit added three open findings (D-015/D-016/D-017):** the `/create` CTA dead-links (frontend, one-line fix), the missing `ocr-completed` publisher (post-OCR chain only reachable by simulation), and the unwired drain (requeued jobs unrecoverable) — all MEDIUM/P2, all with live evidence recorded above; none block the extraction leg, which the audit proved live end-to-end (real UI upload → Tesseract 5.5.3 extraction SUCCESS, conf 0.9517 → `extraction_results`/`document_processing_jobs` PROCESSED).

**All three audit findings are now FIXED (post-audit close, commit `15b59d6` + V7/V8 migrations, 2026-12-08):** D-015 via absolute-route card `href`s (build-clean), D-016 via `OcrCompletedPublisher` wired into the OCR step, and D-017 via the `CaptureJobDrainRunner` + SECURITY DEFINER cross-tenant claim. **Live re-verification the same session:** the drain runner re-claimed both stuck audit jobs (v1/v2) and drove them to `PROCESSED` with fresh Tesseract OCR; the idempotent re-drive re-published the previously-lost `ocr-completed` event, and the real downstream chain populated `document_metadata` → `document_classification` (INVOICE, MATCHED) → `document_confidence` (REVIEW_REQUIRED) → `document_review_queue` (PENDING) with zero simulation. The post-extraction chain is now fully reachable from a real extraction, not just a hand-published event.
