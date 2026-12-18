# PHASE 5 — TODO & Open Items

**Branch:** `Sprint_4` · **Date:** 2026-12-09

## Phase 5 status

| Item | State |
|---|---|
| Backend read surface (paged worklist + 6 per-doc reads + preview + client-name map) | ✅ done, green |
| Frontend API module + screens (list + detail A–H + actions) | ✅ done, green |
| Sprint-4 mock (`reviewQueueData.ts`) deleted | ✅ |
| Backend tests (17-test extended read-surface suite) + full module 274 green | ✅ |
| Frontend tests (rewritten `ReviewQueue.test.tsx` + `StaffDashboard.test.tsx`), full `vitest` 82 + `tsc` clean | ✅ |
| Six Phase-5 reports | ✅ (`PHASE_5_{IMPLEMENTATION,API,TEST_CASES,TEST_EXECUTION,CONNECTIVITY}_REPORT.md` + this) |
| **Strictly-read-only live connectivity against `:8085`** | ⬜ **NOT executed** — runbook ready in `PHASE_5_CONNECTIVITY_REPORT.md`; the 5 live PENDING rows remain PENDING; run on request (no writes) |

## Open by design (do not close in Phase 5 — §9/§6)

- **Return-to-Pending is NOT supported.** The store's transition graph is PENDING→IN_REVIEW only; APPROVED/CORRECTED/REJECTED are **final** (re-decide → 409). The UI intentionally has no "return to pending" control. If the product later wants it, that is a **store + service change** (a new transition + a new audit action), out of scope here.
- **No live decision flows were exercised** — the decision lifecycle is proven by the H2 MockMvc suites (`ReviewStaffApiTest` + the extended suite's test #17). Issuing real decisions would mutate live data, which this phase's read-only constraint forbids.

## Phase 6 handoff (explicitly NOT implemented per §9)

- **Staff correction workflow UX** — the `POST/GET /documents/{id}/corrections` endpoint exists and is untouched; a dedicated correction screen is Phase 6.
- **Automatic filing UX** — the `POST /documents/{id}/file` + `/filing-location` endpoints exist; the review-approve → filing hand-off runs (fault-tolerant, §7/§8 of the service doc), but a filing-management UI is Phase 6.
- **Search-indexing / other pipeline work** — out of scope.

## Follow-up dependency (documented, not a Phase-5 blocker)

- **core-app inbox-preview gap** — capture-service now serves the review screen's preview capture-natively (zero core-app changes). The *core-app* document-preview path still has no general-inbox route (inbox docs have `client_file_id = NULL`, and the preview grant is enforced against a client-file grant). A later **core-app** change would add a `client_file_id = NULL` read path that enforces firm/tenant scope instead of a client-file grant, so non-review document UIs can also preview inbox docs. **Not requested, not started — requires approval before touching core-app** (per the brief's "document the dependency and request approval before modifying it").

## Carried Phase-4 TODOs (non-blocking)

- reg-no / client-ref live coverage.
- OCR-failed E2E case.
- Cleanup of the 16 Phase-4 test docs (**needs approval** — they are live rows).
- Stop the throwaway PG cluster on `:5433` (`~/.tools/pgtest`) once the two native-PG smoke tests no longer need it.
- `OcrStatusBadge` wiring (`DocDrillRow.tsx`) — the unused `OcrStatusBadge`/`OcrBadgeStatus` import was removed this session to reach a clean `tsc`; the badge is still not wired into the drill row (a Phase-4 item, intentionally left).

## Optional (environment-gated backend tests, currently self-skipped)

- `RealOcrPipelineTest` — set `OCR_PYTHON` + `OCR_TESSERACT` (the gitignored `~/.tools/` toolchain) to exercise the real OCR path.
- `DrainClaimFunctionSmokeTest` (cross-tenant claim) + `PostgresTypeBindSmokeTest` — start the disposable native-PG cluster (`SMOKE_PG_*`, `~/.tools/pgtest:5433`) to run the two PG-specific smoke tests.
