# PHASE 5 — Test Execution Report

**Branch:** `Sprint_4` · **Date:** 2026-12-09 · **Run by:** Claude Code

Three independent layers were executed and captured. All green.

---

## 1. Backend — capture-service (Gradle, real H2 service graph)

**Command:** `./gradlew :services:capture-service:test --rerun-tasks` (fresh run, no UP-TO-DATE mask; results re-derived from the timestamp-checked `build/test-results/test/TEST-*.xml`).

**Result:**

```
BUILD SUCCESSFUL in 1m 26s
8 actionable tasks: 8 executed
GRADLE EXIT: 0
```

Aggregated from the 33 result XMLs (newest mtime Wed Dec 9 01:08:08 2026):

| Module | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| `:services:capture-service:test` | **274** | **0** | **0** | **3** |

Phase-5-relevant suites:

| Suite | Tests | F/E/S |
|---|---|---|
| `com.nexora.capture.web.ReviewStaffApiExtendedTest` (the new read surface) | 17 | 0/0/0 |
| `com.nexora.capture.web.ReviewStaffApiTest` (Week-4 decision lifecycle) | — | 0/0/0 |
| `com.nexora.capture.store.DrainClaimFunctionSmokeTest` | 1 | 0/0/**1** |

### The 3 skips are environmental self-skips, not failures

Each is gated on an external fixture the `test` profile does not provision, and self-skips by design:

| Skipped test | Requires | Why it self-skips here |
|---|---|---|
| `RealOcrPipelineTest.a captured document is ocr extracted by the real toolchain…` | `OCR_PYTHON` + `OCR_TESSERACT` (Tesseract 5.5.0 + venv, gitignored under `~/.tools/`) | toolchain env not set on this run |
| `DrainClaimFunctionSmokeTest.the V7 claim function reclaims a stuck QUEUED row cross-tenant` | a disposable native-PG cluster (`SMOKE_PG_*`, the throwaway PG18 on `~/.tools/pgtest:5433`) | native-PG cluster not up for this run |
| `PostgresTypeBindSmokeTest.uuid + timestamp + jsonb round-trip…` | same `SMOKE_PG_*` cluster | same |

**None of the 274 runnable tests fail.** The H2-backed suites (including the 17-test extended read-surface suite and the full decision lifecycle) execute against a **real in-memory database** with the real `ReviewQueueService` / `DocumentReviewQueueStore` / pipeline stores and the real `JwtContextFilter` — so the "verify actual database-backed results" requirement (§8) is met at the H2 layer; the two native-PG smoke tests and the OCR-toolchain test are the optional environment-gated additions.

> **Consumer-group note:** the `test` profile keeps the Kafka listeners idle, so these `@SpringBootTest` suites **cannot** join a live consumer group — the E2E trap (a second consumer stalling `PROCESSED` with no extraction row) does not apply to this run.

## 2. Frontend — clients/web (vitest + tsc + production build)

**Commands (in `clients/web/`):** `npx vitest run`, `npx tsc --noEmit`, `npm run build`.

| Check | Result |
|---|---|
| `npx vitest run` | **Test Files 14 passed (14) · Tests 82 passed (82)** |
| `npx tsc --noEmit` | **exit 0** (clean) |
| `npm run build` | **✓ built** (rolldown; only the pre-existing >500 kB chunk advisory) |

Phase-5-relevant frontend suites:

| File | Tests |
|---|---|
| `ReviewQueue.test.tsx` (the rewritten, non-mock screen) | 11 |
| `StaffDashboard.test.tsx` (live open-count CTA) | 2 |

The mock module `reviewQueueData.ts` is **deleted**; the only remaining references were a doc-comment and the now-rewritten test import. No live importer of the mock exists (verified by grep).

### The 2 type errors fixed to reach a clean `tsc`

1. **`Array.at` not in the `lib` target** (`ReviewQueue.test.tsx`): `mocks.list.mock.calls.at(-1)` → replaced with `mocks.list.mock.calls[mocks.list.mock.calls.length - 1]`.
2. **Unused imports + a `document` shadowing bug** (`ReviewQueue.tsx`): dropped the unused `type ReactNode` and `type ReviewQueuePageResponse`; and renamed the `useQuery` result `document` → `docInfo` because the local `document` const shadowed the global `document` (breaking `document.getElementById` and `document.isLoading`/`document.error` at the `ReviewPreviewPanel` call site). The scroll handler now uses `window.document.getElementById(...)`.

## 3. What "database-backed" means here (and what it doesn't yet cover)

- **Covered:** every list/detail/preview/decision read returns rows from a real database (H2 in the backend suites) through the real store SQL; the frontend renders exactly the shape the facade emits (type-checked). This satisfies §8's "verify actual database-backed results."
- **Not yet executed in this session:** the strictly-read-only **live** `:8085` leg against the running service + shared PostgreSQL (the 5 live PENDING rows + preview bytes + 401/403/cross-tenant negatives). That is documented as a read-only runbook in `PHASE_5_CONNECTIVITY_REPORT.md` and was **not** run here (execution was halted by the owner after implementation + tests). No live queue row was mutated by any Phase-5 work.
