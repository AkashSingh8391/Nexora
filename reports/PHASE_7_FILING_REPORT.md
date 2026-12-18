# PHASE 7 — Automatic Filing & Final Document Placement · Filing Report

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

## Filing path summary

```
APPROVED / CORRECTED queue row
  │  (review decision — the filing INPUT and provenance)
  ▼
FilingService.file(tenant, firm, doc, method, actor)
  │  1. queue row is APPROVED/CORRECTED?        else refuse (rejected/unresolved never file)
  │  2. client = CORRECTED assignment || confirmed suggestion   else FAILED (no guess)
  │  3. dedicated client file (find-or-create, unique-index safe)  else EXCEPTION
  │  4. write-grant check (human actor; "*" bypasses)           else FAILED
  │  5. effective FY (correction > extraction)                 else EXCEPTION
  │  6. destination type/category (corrected > classification > snapshot)  else EXCEPTION
  ▼
record intent (single document_filing row)  →  PENDING/FAILED/EXCEPTION ⇒ FILING
  ▼
find-or-create <client-file root> / FY <year> / <PRD category>   (reuse, never duplicate)
  ▼
UPDATE files.folder_id = <leaf folder> WHERE tenant+firm      (0 rows ⇒ FAILED)
  ▼
FILING ⇒ FILIED   (attempts++, last_error cleared, provenance + method recorded)
  ▼
seal document_filing.completed audit event (hash-chained)
```

## Destination template

`<dedicated client file (matter_ref='DEFAULT')> → <"FY {year}"> → <PRD category subfolder>`

- FY folder name from `CAPTURE_FILING_FY_FOLDER_FORMAT` (default `FY {0}`).
- Category subfolder from `FilingProperties.categoryFolders` (the 9 PRD categories).
- Reuses any manually-created folder of the same path (live `UNIQUE(tenant, client_file,
  path)` index) — manual and template folders coexist; no new hierarchy is invented.

## Status state machine (`document_filing.status` — NEW, not the V28 lifecycle)

`PENDING` (approved, not yet placed) → `FILING` (attempt in flight) → `FILIED` (terminal,
idempotent) | `FAILED` (retryable, `last_error` set) | `EXCEPTION` (undeterminable — not
guessed). Only retryable states may re-enter FILING; a FILIED record is immutable to a
second trigger.

## Wasabi

The original object is **never moved or duplicated**: only `files.folder_id` is repointed.
Preview/download keep working because they read the (unchanged) document row's
`storage_key`. A storage/DB failure lands the record on `FAILED` with the reason and is
safely retryable. No false success: placement success is only ever a FILIED record.

## Configuration switch

| Switch | Default | Effect |
|---|---|---|
| `CAPTURE_FILING_AUTO_FILE_ENABLED` | `false` | `true` = approval places the doc in the same call (method AUTO). `false` = approval records a PENDING intent; placement waits for an authorized STAFF_ASSISTED / MANUAL_RETRY trigger. |
| `CAPTURE_FILING_FY_FOLDER_FORMAT` | `FY {0}` | the FY folder name template. |

Current deployment posture: auto-file **off** (safe default) — verified by
`ReviewQueueFilingIntegrationTest` (PENDING intent, no immediate placement).

## Success criterion (brief §"Never claim filing success based only on an API response")

Filing success is asserted only from a **FILIED** `document_filing` record (folder id +
path + FY + method + filed_at + attempts) — never from a transport response alone. The
integration tests read the DB row and the `files.folder_id` to confirm actual placement.

## Security posture

Every op is tenant+firm-scoped under the acting `TenantContext` (RLS is the second layer).
Cross-firm placement is impossible (`WHERE tenant_id AND firm_id`). Approval state, folder
ownership, and the write grant are all validated; undeterminable destinations fail closed
(EXCEPTION), they never guess. No core-app / identity-service / V28 change; no Search
Indexing.
