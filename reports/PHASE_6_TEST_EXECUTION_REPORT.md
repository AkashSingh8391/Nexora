# PHASE 6 — Staff Correction & Document Approval · Test Execution Report

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

## Frontend — `clients/web`

Command: `npx vitest run` (whole suite) and `npx tsc --noEmit`.

| Suite | Result |
|---|---|
| `ReviewQueue.test.tsx` (list + detail + Phase-6 panels) | **16 / 16 passing** |
| Full `clients/web` vitest run | **87 / 87 passing** across 14 files |
| `tsc --noEmit` | **clean** (0 errors) |

New Phase-6 cases in `ReviewQueue.test.tsx` (all green):
- M1 save metadata correction + original preserved (asserts `correct` payload + history row).
- M3 invalid correction (400) surfaces a field-level error.
- A1 firm-client search drives `clientsApi.list({ search, status:'ACTIVE' })`.
- A2 assign an existing client → `decide(CORRECTED, assignedClientId)` + confirm.
- F1/F2 filing status/destination + retry a FAILED filing → `fileDocument('doc-1','STAFF_ASSISTED')`.
- F3 no filing record (a genuine 404 `AxiosError`) renders the empty state.

Notes:
- The correction panel echoes extracted originals (e.g. `2025/26`, `1250.00`) so the
  metadata-assertions switched to `getAllByText` counts (values now appear in 2+ panels).
- 12 fields share the "Correct" label → the save click is scoped with `within(fieldCard)`.
- `FilingStatusPanel` detects 404 only via `apiStatusOf(error)` (a real `AxiosError`), so the
  mock rejects with a constructed `AxiosError` (status 404), not a plain `Error`.

## Backend — `services/capture-service`

Command: `./gradlew :services:capture-service:test --tests "com.haawks.capture.correction.*"
--tests "com.haawks.capture.review.*"`.

| Suite | Result |
|---|---|
| `CorrectionServiceTest` | **12 / 12 passing** |
| `ReviewQueueServiceTest` | **20 / 20 passing** |
| (adjacent, run as part of Phase 7 verification) `FilingServiceIntegrationTest` 17, `ReviewQueueFilingIntegrationTest` 7 | passing, 0 failures |

DB persistence of the versioned correction rows (original + corrected value, version,
correctedBy, correctedAt) is asserted inside `CorrectionServiceTest`.

## Outcome

All Phase-6 correction / assignment / approval / audit behaviour is wired and tested.
**No fabricated results**: every number above is the actual gradle/vitest/tsc output of this
run. The read-only live-connectivity leg (asserting these endpoints against the shared
Postgres with real staff JWTs) is not executed here — it is carried in the Phase 8
connectivity report as a read-only runbook, consistent with the Phase 5 posture.
