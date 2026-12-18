# PHASE 7 — Automatic Filing & Final Document Placement · Test Execution Report

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

## Backend — `services/capture-service` (real H2 `tenant_common` DB, no mock stores)

Command: `./gradlew :services:capture-service:test --tests "com.haawks.capture.filing.*"`

| Suite | Result |
|---|---|
| `FilingServiceIntegrationTest` | **17 / 17 passing** |
| `ReviewQueueFilingIntegrationTest` | **7 / 7 passing** |
| Total (filing) | **24 / 24, 0 failures** |

Coverage (method-level, all green):
- **P1/P2** approved doc → placed into client-file / FY / category folders (`…is placed into
  its client file year and category folders`).
- **I1** re-triggering a FILIED doc is a no-op, single record, no re-move.
- **I5/P-reject** a rejected doc never enters filing; an item with no queue row cannot file.
- **I5** approved with no resolved client → filing `FAILED` (not a guess).
- **I4** no financial year → `EXCEPTION`, no folder created; supplying the year via a
  **correction** lets the retry succeed.
- **I4** no determinable category → `EXCEPTION`.
- **I5** unknown suggested client (no dedicated file) → undeterminable `EXCEPTION`.
- **P4/P5** a second doc into the same destination **reuses the existing folders**.
- **I6** staff-assisted filing without a write grant **fails**; with a grant **succeeds**;
  a wildcard role bypasses the object-tier; an inactive user holds no role and is denied;
  a read-only grant does **not** satisfy a write filing.

`ReviewQueueFilingIntegrationTest` (approval hand-off, 7 passing):
- auto-file **on**: an approval files the document in the same call.
- auto-file **off**: an approval records a PENDING intent and placement waits.
- a repeated approval seals **no second event** and creates **no duplicate record** (idempotent).
- a rejected document never enters filing.
- a corrected-then-approved document files under the **corrected** client + category.
- an undeterminable destination records an exception but **the approval stands**.
- an approval with no resolved client records the filing as FAILED, not a guess.

## Frontend — `clients/web`

Command: `npx vitest run` → **87 / 87 passing** (14 files). Filing cases in
`ReviewQueue.test.tsx`: F1 status+destination, F2 retry a FAILED filing
(`fileDocument('doc-1','STAFF_ASSISTED')`), F3 no filing record (404 `AxiosError`) empty
state. `tsc --noEmit` clean.

## §6 Wasabi / preview-after-filing (verified by code + test, not live storage)

`FilingServiceIntegrationTest` asserts `files.storage_key` is unchanged by a filing (the
object is never moved/duplicated) and only `files.folder_id` moves. Live Wasabi
PUT/GET-after-file (and a forced storage failure) are **not** executed here — they are
recorded as a read-only connectivity item in the Phase 8 connectivity report, so a live
storage fault is never faked.

## Outcome

Every Phase-7 §2–§9 behaviour is implemented and covered by a passing, DB-backed test.
**No fabricated results.** The single environment switch `CAPTURE_FILING_AUTO_FILE_ENABLED`
(default `false`) is the only runtime choice; the deployment posture (PENDING intent +
authorized staff trigger) is the tested default path.
