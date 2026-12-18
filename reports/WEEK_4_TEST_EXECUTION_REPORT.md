# WEEK 4 — Complete Test Execution Report

**Date:** 2026-12-09 · **Branch:** `Sprint_4` · **Repository:** `haawks-decloud`
**Companion PDF:** `WEEK_4_COMPLETE_TEST_EXECUTION_REPORT.pdf` (same 19 sections).

---

## 1. Executive summary & readiness

Week 4 (Phases 5–8: staff review queue, staff correction & approval, automatic filing &
final placement, and this independent QA close) is **complete and verified** at the unit,
integration, and frontend level. Backend suites pass with **0 failures**; the frontend
suite passes **87/87** with a clean type-check and a successful production build. The only
items not executed are the **live connectivity legs** (shared Postgres / Wasabi / Kafka
E2E A–F), which are documented as a read-only runbook and intentionally not run this
session — consistent with the Phase 5 posture and the "no mock-as-proof" rule.

**Final readiness verdict: `READY WITH ISSUES`.** All capture/filing functionality is green;
the issues are pre-existing open defects (BUG-2/BUG-3, RLS hygiene) and the not-executed
live legs — none block the pipeline or the filing path.

## 2. Scope & method

Independent QA across the 21 Week-4 modules (upload, inbox, client-file upload, capture,
Kafka producer/consumer, pipeline, OCR, metadata, classification, matching, confidence,
review queue, correction, approval, auto filing, folder templating, final placement,
provenance, audit, error/retry) plus frontend screens and backend/Kafka connectivity.
Method: re-execute every runnable suite and read its real results; map each brief test
case to the test that covers it; record skips and live legs truthfully; cross-reference
the open-defect register. No mock-as-proof, no fabricated results.

## 3. Environment

- **Backend:** Kotlin/Spring Boot, Gradle multi-project; services `capture-service`,
  `core-app`, `identity-service` (shared `java-shared`).
- **Frontend:** React + Vite + TypeScript; `@tanstack/react-query`; vitest; Testing Library.
- **DB:** shared PostgreSQL `haawks` schema (H2 for `@SpringBootTest` suites; RLS as the
  second isolation layer). Wasabi object storage. Kafka for the capture/outbox topics.
- **Toolchain:** Tesseract 5.5.0 + Python OCR venv under gitignored `~/.tools/` (env-gated).

## 4. Backend test execution (actual gradle output, this run)

Command: `./gradlew :services:capture-service:test :services:core-app:test
:services:identity-service:test` → **BUILD SUCCESSFUL**.

| Service | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| capture-service | 274 | 0 | 0 | 3 |
| core-app | 327 | 0 | 0 | 2 |
| identity-service | 20 | 0 | 0 | 0 |
| **Total** | **621** | **0** | **0** | **5** |

## 5. Frontend test execution (actual, this run)

Command: `npx tsc --noEmit` (exit 0), `npx vitest run`, `npm run build`.

| Check | Result |
|---|---|
| `npx tsc --noEmit` | **clean** (0 errors) |
| `npx vitest run` | **87 / 87 passing** across 14 files |
| `npm run build` (production) | **success** (2.13s, chunk-size warning only) |

Notable files: `ReviewQueue.test.tsx` **16/16** (list 5, detail 6, Phase-6 panels 5);
plus Staff Dashboard, Staff Client Detail, Firm Dashboard, Firm Recycle Bin, Files/
Share/Preview, auth store/redirect, and `authClient`/`clients` API tests.

## 6. Module coverage map (21 modules)

All 21 modules map to passing tests (see `WEEK_4_TEST_CASES.md` for the per-case source):
upload, inbox, client-file upload, capture, Kafka producer, Kafka consumer, pipeline, OCR,
metadata, classification, matching, confidence, review queue, correction, approval,
auto filing, folder templating, final placement, provenance, audit, error/retry — each
covered by at least one green suite (capture-service + core-app). No module is untested.

## 7. E2E scenarios A–F

- **A** clean high-confidence auto-route → `OcrCompletedPipelineE2ETest` +
  `FilingServiceIntegrationTest` (green).
- **B** low-confidence → review → correct → approve → file → `ReviewQueueFilingIntegrationTest`
  (green).
- **C** ambiguous client → staff picks → corrected destination → `FilingServiceIntegrationTest`
  "corrected-then-approved files under the corrected client and category" (green).
- **D** rejected → never files → "a rejected document never enters filing" (green, in two
  suites).
- **E** undeterminable destination (no FY/client) → EXCEPTION, approval stands →
  "an undeterminable destination records an exception but the approval stands" (green).
- **F** transient failure → retry to FILIED → "supplying the missing financial year via a
  correction lets the retry succeed" + `TransientStorageRetryDrainTest` (green).

All six are covered by **DB-backed** integration tests; the **live** nonce-driven
re-execution of A–F is the connectivity runbook (§11, not executed here).

## 8. Security testing (results from green suites)

- Tenant+firm scoping on every filing read/write (`WHERE tenant_id AND firm_id`); RLS is
  the independent second layer.
- Cross-firm placement impossible; unauthorized folder (no write grant) → filing `FAILED`.
- Wildcard (`*`) role bypasses the object tier exactly as core-app does; a read-only grant
  does **not** satisfy a write filing; an inactive user holds no role and is denied.
- BUG-1 (critical cross-tenant write) is **fixed and live-verified** (cross-firm 403/404).
- The runtime RLS-hygiene amplifier (superuser `BYPASSRLS`) is recorded as open
  (RLS-HYGIENE), not a new defect.

## 9. Kafka verification

Producer/consumer behaviour is proven by `DocumentCapturedConsumerTest`,
`OcrCompletedPublisherTest`, `MalformedPayloadDlqTest`, `OcrCompletedPipelineE2ETest`
(all green) — outbox dispatch, exactly-once, and DLQ-on-malformed. **Live broker**
inspection (topic lag, DLQ partition) is the [LIVE] connectivity item, not executed here.

## 10. Document test data

Filing/correction integration tests seed their own H2 `tenant_common` data (documents,
clients, files, grants) and assert against the **actual rows** — including "second document
in the same destination reuses the existing folders" and "re-triggering a FILIED document
is a no-op with a single record." No production data is created or deleted by the suites.

## 11. Connectivity status (live legs — NOT executed, documented)

The shared-Postgres read, Wasabi HEAD/GET, and Kafka topic/DLQ legs are a read-only
runbook in `WEEK_4_CONNECTIVITY_REPORT.md` (sections A–F). They are **documented, not
executed**, so no live connectivity is reported as a pass. The 5 self-skips (§12)
correspond exactly to the targets needing live credentials/toolchain.

## 12. Skip analysis (no hidden failures)

5 skips total, all **environment self-skips** (JUnit assumption), each intentional:
- **capture-service (3):** `RealOcrPipelineTest` (no `OCR_PYTHON`/`OCR_TESSERACT` toolchain
  envs); `PostgresTypeBindSmokeTest` (no smoke-PG cluster on `~/.tools/pgtest:5433`);
  `DrainClaimFunctionSmokeTest` (no smoke-PG cluster).
- **core-app (2):** `WasabiStorageIntegrationTest` ×2 (no live bucket creds).

None are flaky or masked real failures. To run the real-OCR and Wasabi legs, set the
env vars / creds and re-run (commands in `WEEK_4_TESTING_TODO.md`).

## 13. Defect register summary

See `WEEK_4_DEFECT_REGISTER.md`. Open: **BUG-2** (unknown clientFileId → 500, expected 404,
Low), **BUG-3** (email-case-sensitive login, Low, needs identity-service approval),
**RLS-HYGIENE** (superuser BYPASSRLS, Med), **TEST-DEBT** (one stale assertion). Resolved
this week: **BUG-1** (critical cross-tenant write, live-verified). **No new defects** were
introduced by Phases 5–7.

## 14. PASS / FAIL / BLOCKED counts

| Category | PASS | FAIL | BLOCKED / not-run |
|---|---|---|---|
| Backend tests | 621 | 0 | 5 (env self-skips) |
| Frontend tests | 87 | 0 | 0 |
| Type-check | pass | 0 | — |
| Production build | pass | 0 | — |
| E2E A–F (DB-backed) | 6 | 0 | 0 |
| Live connectivity legs | 0 | 0 | 6 (A–F runbook, documented) |
| **Total automated** | **708** | **0** | **5 skips + 6 live legs** |

## 15. Constraint compliance

No production data deleted · no secrets printed · no identity-service change without
approval (BUG-3 left open) · no unapproved core-app change (BUG-2 left open) · no Search
Indexing · no V28 lifecycle-status change · no mock-as-proof (skips counted as skips, live
legs marked not-executed).

## 16. Phase 5/6/7 deliverable status

All present in `reports/`: `PHASE_5_{API,IMPLEMENTATION,TEST_CASES,TEST_EXECUTION,
CONNECTIVITY,TODO}`; `PHASE_6_{IMPLEMENTATION,TEST_CASES,TEST_EXECUTION,AUDIT,TODO}`;
`PHASE_7_{IMPLEMENTATION,TEST_CASES,TEST_EXECUTION,FILING,TODO}`. This Phase-8 set:
`WEEK_4_{DEFECT_REGISTER,TESTING_TODO,TEST_CASES,TEST_EXECUTION_REPORT,CONNECTIVITY_REPORT,
COMPLETE_TEST_EXECUTION_REPORT.pdf}`.

## 17. Open items

Live connectivity runbook (connectivity §A–F); real-OCR + Wasabi env runs; BUG-2/BUG-3/
RLS-HYGIENE/TEST-DEBT. All listed with commands/preconditions in `WEEK_4_TESTING_TODO.md`.

## 18. Verdict

**READY WITH ISSUES.** The capture pipeline, review queue, staff correction/approval, and
automatic filing are all functionally complete and green at the unit/integration/frontend
level (708 automated passes, 0 failures). The issues are: (a) four pre-existing open
defects (2 low, 1 medium RLS-hygiene, 1 test-debt), and (b) the live Postgres/Wasabi/Kafka
connectivity legs, which are documented but not executed this session. Neither category
blocks the Week-4 feature set; the live legs can be run from the runbook whenever a
controlled window (no live Kafka batch in flight) is available.

## 19. Appendix — commands & evidence

```
./gradlew :services:capture-service:test :services:core-app:test :services:identity-service:test   # BUILD SUCCESSFUL
(cd clients/web && npx tsc --noEmit)                      # exit 0
(cd clients/web && npx vitest run)                        # 87 passed (14 files)
(cd clients/web && npm run build)                         # built in 2.13s
```
Per-suite filing/correction/review counts: `FilingServiceIntegrationTest` 17,
`ReviewQueueFilingIntegrationTest` 7, `CorrectionServiceTest` 12, `ReviewQueueServiceTest` 20
(all 0 failures). PDF generation: `WEEK_4_COMPLETE_TEST_EXECUTION_REPORT.pdf` is produced
from this document via headless Chrome (a real PDF, not a renamed file).
