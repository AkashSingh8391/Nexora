# PHASE 7 — Automatic Filing & Final Document Placement · Implementation Report

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

Phase 7 completes the placement of approved documents into the firm's client-file folder
tree. Like Phase 6, it is **reuse-first**: the entire filing engine was already built and
database-backed on the shared Postgres; this phase verifies it against the brief (§1–§11),
wires the last UI seam (filing status / destination / retry on the review detail screen),
and records the environment switch. **No core-app, identity-service, or migration change.**

---

## 1. §1 Audit of the existing filing components (all present, reused)

| Component | File | Role |
|---|---|---|
| `FilingService` | `capture/filing/FilingService.kt` | trigger/retry orchestration; fail-closed; idempotent |
| `FilingStore` | `capture/filing/FilingStore.kt` | `tenant_common.document_filing` state machine (PENDING→FILING→FILIED/FAILED/EXCEPTION) |
| `FilingContextStore` | `capture/filing/FilingContextStore.kt` | DB-level reuse of core-app's `client_files`/`folders`/`files`/grants (find-or-create, move, provenance, write-grant) |
| `FilingProperties` | `capture/filing/FilingProperties.kt` | `autoFileEnabled` (`${CAPTURE_FILING_AUTO_FILE_ENABLED:false}`), FY folder format (`${CAPTURE_FILING_FY_FOLDER_FORMAT:FY {0}}`), the 9 PRD category folders |
| approval→filing hand-off | `review/ReviewQueueService.kt` (`filingHandOff`) | AUTO files immediately only when the switch is on; otherwise records a PENDING intent |
| UI | `ReviewCorrection.tsx` → `FilingStatusPanel` | filing status + final folder + retry via `/documents/{id}/filing-location` + `/documents/{id}/file` |

## 2. §2 Filing trigger flow (implemented in `FilingService.file`)

1. read the APPROVED/CORRECTED review-queue row (a REJECTED or non-open item is **refused** —
   "rejection / unresolved items do not enter automatic filing");
2. resolve the client (a CORRECTED assignment wins, else the pipeline's confirmed
   suggestion; **none → `FAILED`, not guessed**);
3. resolve the dedicated client file (`find-or-create`, race-safe on the partial unique
   index; absent/foreign client → `EXCEPTION`);
4. two-tier grant check for a human actor (`*` role bypasses; otherwise a live WRITE
   grant on the destination client file; no grant → `FAILED`);
5. effective financial year (a staff **correction wins** over extraction; undeterminable →
   `EXCEPTION`);
6. destination type/category (corrected values win, else classification row, else the
   enqueue snapshot — never invented);
7. record the intent (single record, no duplicates §7); enter the attempt
   (PENDING/FAILED/EXCEPTION → FILING);
8. **place**: find-or-create the FY folder, then the PRD category subfolder, then point the
   document's `files.folder_id` at the destination (0 rows moved → `FAILED`);
9. land the attempt (FILING → FILIED, `attempts++`, provenance + method recorded,
   `last_error` cleared) and **seal the audit chain**.

## 3. §3 Client-file placement (the 9 PRD categories)

`FilingProperties.categoryFolders` maps each of the 9 PRD categories to its standard
subfolder name (e.g. `SOURCE_FINANCIAL_RECORDS` → "Source Financial Records"). Placement is:
`<dedicated client-file root> → <FY <year> folder> → <PRD category subfolder>`, and the
document row's `folder_id` is updated to the leaf folder. The correct client / file / FY /
category / parent are all validated before the move; the document ↔ folder association is
the record of placement.

## 4. §4 Folder templating — reuse, never duplicate

`FilingContextStore.findOrCreateFolder`:
- a **manual** folder with the same name at that level is **reused**, not duplicated —
  the live `UNIQUE (tenant_id, client_file_id, path)` index guarantees one folder per path;
- only a genuinely missing template level is created;
- manual + template folders **coexist** in the same tree (the unique index is on full path,
  so a manually-named "FY 2026/27" subfolder and the template one are the same path and
  are shared, not forked);
- a new hierarchy is **not** invented — the shape is client-file root → FY folder →
  category subfolder, matching core-app's own folder model.

## 5. §5 Provenance

The filing record stores, per document: `original_filename`, `original_storage_key`,
`document_id`, `client_id`, `client_file_id`, `tenant_id`, `firm_id`, `final_folder_id`,
`final_folder_path`, `captured_at`, `filed_at`, `method` (AUTO / STAFF_ASSISTED /
MANUAL_RETRY), and `approved_by` / `filed_by`. The audit chain seals a
`document_filing.completed` event with the full destination detail on every success.

## 6. §6 Wasabi — the original object is NEVER moved or duplicated

`FilingContextStore.moveDocumentToFolder` only updates the `files.folder_id` association;
the Wasabi object (`storage_key`) is untouched. Preview / download keep working after filing
because they read the document row (unchanged storage ref), not a physical file location.
Ownership (tenant/firm) is validated on the move (`WHERE tenant_id AND firm_id`); a 0-row
move is a **recorded failure**, never a success. A Wasabi/DB failure lands the record on
`FAILED` with the reason and is safely retryable.

## 7. §7 Idempotency + error handling (all handled, fail-closed)

| Situation | Behaviour |
|---|---|
| repeated filing / duplicate event | a FILIED record is returned untouched (no re-move, no 2nd record) |
| existing folder | reused via the unique index (no duplicate) |
| missing folder | created per template, else reused |
| missing financial year | `EXCEPTION`, undeterminable destination — not guessed |
| invalid / unresolved client | `FAILED` (no resolved client) |
| unauthorized folder (no write grant) | `FAILED`, no grant on the destination |
| Wasabi / DB failure | the attempt lands `FAILED` with `last_error`; safe retry |
| no false success | `FilingService` never throws a domain failure; it returns a `FilingOutcome` with status + reason; only a FILIED outcome is a success |

## 8. §8 Frontend (wired this phase)

`FilingStatusPanel` on the review detail screen shows filing status, the assigned client,
financial year, the final folder path, the filed-at timestamp, and the failure reason, with
a retry (`File now` / `Retry filing`) for a PENDING/FAILED/EXCEPTION record. The placed
document then appears in its actual client file (the `folder_id` move is the single source
of truth; no second location is created).

## 9. §9 Security

Every filing op is tenant+firm-scoped and runs under the acting `TenantContext` (RLS is the
independent second layer). Cross-firm placement is impossible: the move is `WHERE tenant_id
AND firm_id`. Approval state, folder ownership, and the write grant are all validated; the
flow is **fail-closed** — an undeterminable destination records an EXCEPTION, it does not
guess a folder.

## 10. Configuration

`CAPTURE_FILING_AUTO_FILE_ENABLED` (default `false`) is the single switch that makes
approval place the document immediately. With it off, approval records a PENDING intent and
placement waits for an authorized staff trigger/retry (STAFF_ASSISTED / MANUAL_RETRY) —
which is the safe default and the current deployment posture. `CAPTURE_FILING_FY_FOLDER_FORMAT`
defaults to `FY {0}`.

## 11. §12 Deliverables

`PHASE_7_TEST_CASES.md`, `PHASE_7_TEST_EXECUTION_REPORT.md`, `PHASE_7_FILING_REPORT.md`,
`PHASE_7_TODO.md` — this file. **No core-app / identity-service change, no V28
lifecycle-status change, no Search Indexing.** Filing success is only ever reported from a
FILIED record, never from an API call alone.
