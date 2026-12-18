# Connector Backfill Workflow — Matching-Driven Destination (Task B)

**Branch:** `develop` · **Date:** 2026-12-14 · **Status:** DONE + verified (tests + live E2E) · **Uncommitted** (per task constraint: no git commit/push)

## 1 · Root cause

The backfill destination was **structurally mandatory** at every layer:

```
BackfillRequest.clientFileId (non-null)
  → BulkImportService.backfill  require(clientFileExists)
  → BulkImportStore.createRun(clientFileId)   bulk_imports.client_file_id UUID NOT NULL (V2)
  → BulkImportWorker storage key  $tenant/$firm/$clientFileId/…
  → CaptureHandoff.registerAndEnqueue(clientFileId)   files / document_captures.client_file_id set at capture
  → outbox DOCUMENT_CAPTURED payload clientFileId  → pipeline owner-anchor (0.20 weight)
```

The UI "File into client file" dropdown was a surface of this chain. The capture pipeline
(V32 core) **already** supports the general-inbox lane (`files.client_file_id` NULL,
outbox payload **omits** `clientFileId` → matching runs, no owner-anchor) — the connector was
simarily blocked by its own NOT NULL column and non-null DTO.

## 2 · Design decision (user-approved)

- **Default lane:** select source folders → backfill with **no** client file → documents capture
  **unassigned** (`client_file_id = NULL`, storage `…/inbox/…`) → existing pipeline
  (OCR → classify → match → confidence, strict 0.90 floor, **unchanged**) → high-conf auto-file /
  everything else → **staff review queue** → staff approval/assignment completes filing.
- **Manual lane preserved:** optional client-file selection (and ZIP import) still files into the
  pre-assigned client file — backward compatible.
- **Thresholds untouched:** strict 0.90 auto-match floor (user decision, 2026-12-14). Consequence:
  an unanchored single-client match tops out at **0.80** (no 0.20 owner-anchor) → **all**
  matching-driven documents enter the review queue; auto-filing completes only after staff
  approval. This is the documented expectation, not a defect.

## 3 · Files changed

### Backend — connector-service (all under `services/connector-service/`)
| File | Change |
|---|---|
| `db/migration/V7__bulk_imports_optional_destination.sql` | **NEW** — additive: `ALTER TABLE tenant_common.bulk_imports ALTER COLUMN client_file_id DROP NOT NULL` |
| `src/test/resources/schema-h2.sql` | `bulk_imports.client_file_id` nullable (mirrors V7); `files`/`document_captures.client_file_id` nullable (mirrors core V32) |
| `bulk/BulkImportStore.kt` | `Run.clientFileId: UUID?`; `createRun` binds nullable (NULL on Postgres + H2) |
| `bulk/BulkImportService.kt` | `backfill(…, clientFileId: UUID?, …)`; guard now `clientFileId?.let { require(destinationLive) }` — a **present** destination is still validated live-in-firm; absent = matching-driven. `importZip`/`importStaged` unchanged (manual lane stays mandatory) |
| `bulk/BulkImportWorker.kt` | storage segment: `run.clientFileId ?: "inbox"` |
| `handoff/CaptureHandoff.kt` | `registerAndEnqueue(clientFileId: UUID?, …)`; outbox payload **omits** `clientFileId` when null (pipeline treats as "run matching") |
| `bulk/AutomaticCapture.kt` | continuous-capture watch `destination: UUID? = null` (legacy watch JSON back-compat via Jackson default) |
| `web/ConnectorStaffController.kt` | `BackfillRequest.clientFileId: String? = null`; endpoint passes nullable destination through to service + automatic capture |

### Backend — capture-service / core-app
**No code changes.** The pipeline is already NULL-safe end-to-end (V32 inbox lane,
`DocumentCapturedEvent.clientFileId: String?`, `ClassificationMatchingService` owner-anchor `?.let`);
`ConfidenceEvaluator` floors untouched.

### Frontend — `clients/web/`
| File | Change |
|---|---|
| `src/lib/api/connector.ts` | `backfill(sourceType, clientFileId \| null, folders?, automatic?)` — sends `clientFileId` only when set; `automatic.clientFileId` nullable |
| `src/features/connectors/Connections.tsx` | BackfillModal: mandatory Select **removed** → OPTIONAL fieldset ("File everything into one client file", default "Auto-match each document"); Start enabled on folder selection alone; copy explains per-doc matching + review-queue behavior; continuous-capture status shows "auto-match (staff review queue)" when unanchored. `ZipImportCard` unchanged (manual lane) |

## 4 · DB change

- **V7 (connector-service, additive):** `bulk_imports.client_file_id` → nullable. No data touched,
  no RLS policy change (tenant policy checks `tenant_id`, firm-scope V34 checks `firm_id`).
- **Applied to the shared remote dev Postgres** (`201.18.201.83/haawks`) **with explicit user
  approval** (Flyway, as `postgres`, via connector bootRun — "now at version v7"; live column
  verified `client_file_id | YES`).

## 5 · Updated workflow

```
Connections → Google Drive (or local/demo) → pick folders → Start backfill (no client file needed)
  → bulk_imports run (client_file_id = NULL)
  → per doc: capture into firm inbox lane  files.storage_key = <tenant>/<firm>/<…|clientFile>/…
       files.client_file_id = NULL · outbox DOCUMENT_CAPTURED (payload omits clientFileId)
  → core-app outbox dispatcher → Kafka → capture-service
  → OCR → classification → client matching (NO owner-anchor: max 0.80) → confidence evaluation (0.90 floor)
  → MATCHED ≥0.90: AUTO_FILED (drain places in the client's taxonomy folder)
  → REVIEW_REQUIRED / AMBIGUOUS / UNMATCHED: staff review queue (suggestion + evidence shown)
  → staff approve / assign (CORRECTED) / reject   →   filing completes into the correct client file
Manual lane (unchanged): optional client-file selection / ZIP import → direct pre-assigned filing.
Continuous capture: new files in watched folders flow through the SAME lane.
```

## 6 · Tests — actual results

| Suite | Command | Result |
|---|---|---|
| connector-service full | `./gradlew :services:connector-service:test` | **BUILD SUCCESSFUL** (all classes, incl. new tests: `BulkImportServiceTest` 11/11, `CaptureHandoffTest` 6/6, `ConnectorStaffApiTest` 14/14 (1 env-gated skip)) |
| capture-service | `./gradlew :services:capture-service:test` | **BUILD SUCCESSFUL** (untouched code, regression) |
| core-app | `./gradlew :services:core-app:test` | **BUILD SUCCESSFUL** (untouched code, regression) |
| frontend typecheck + unit | `tsc --noEmit`; `vitest run` | clean; **138 passed / 1 skipped** |
| frontend production build | `npm run build` | **exit 0** (tsc + vite) |
| **Live E2E** | `bash scripts/connector-matching-backfill-live-e2e.sh` | **34 PASS / 0 FAIL / 0 SKIP** — isolated tenant `19e43e92-e6d9-4f96-ae5e-6f4982138f26` (run 406c487d) |

New/changed unit + API tests prove:
- backfill **without** destination → 200, docs captured with `files.client_file_id IS NULL`,
  outbox payload has **no** `clientFileId` key, storage under `…/inbox/…`
- empty folder selection → rejected **before** a run row exists (API 400 + service IAE)
- manual lane (client file selected) → unchanged behavior; foreign/missing client file still refused
- unassigned handoff → `files` + `document_captures` NULL, outbox row present, wire key omitted

The live E2E proves the complete backend chain on real infra (remote PG + Kafka :9094 + Wasabi
+ OCR toolchain + live services): connect → matching-driven backfill `POST {}` → NULL-destination
run → unassigned captures → outbox→Kafka→capture pipeline → confidence (both docs under the 0.90
floor, per the no-anchor cap) → review queue (both docs, evidence shown) → staff decision
(invoice: staff CORRECTED + assign to Acme → document moved into Acme's DEFAULT client file,
method STAFF_ASSISTED; filing row EXCEPTION-safe "financial year not determinable; placed in the
assigned Client File root until year metadata is corrected" — the documented root+EXCEPTION lane,
not a mis-file) → guards (no mis-file elsewhere, provider originals untouched, re-backfill dedup
`captured=0, skipped=2`; the unmatched agreement stays PENDING in the queue — it never vanishes).

## 7 · Remaining issues / notes

1. **Expected behavior, not a defect:** with strict 0.90 and no file-anchor, unanchored matches
   cap at 0.80 → every matching-driven document currently lands in the review queue. If the product
   later wants unanchored high-similarity names to auto-file, that is a **capture-service
   threshold decision** (context-aware floor) — deliberately out of scope this task.
2. **Extractor observation (pre-existing, out of scope):** OCR extraction glued the address line
   onto the client name ("Acme Legal LLC 1200 Harbor Street"), so the invoice matched **UNMATCHED**
   (0.00) rather than REVIEW_REQUIRED with a suggestion. The queue item still carried the Acme
   evidence and the staff CORRECTED+assign path completed the filing. A name-cleaning improvement
   in `MetadataExtraction`/`ClientMatcher` would convert such docs to a *suggested* match.
3. **`FilingContextStore.kt`** (capture-service) carries a pre-existing uncommitted diff from an
   earlier task (stray text inside a KDoc) — not created by this task, compile-safe, left as-is.
4. Live E2E rows for the isolated tenants remain in the shared dev DB (by design, like prior
   week-4 legs).
5. **Nothing committed** — all changes are working-tree only on `develop` (task constraint).

## 8 · Production deployment requirements

- **DB:** apply `V7__bulk_imports_optional_destination.sql` via Flyway (additive, non-blocking;
  applied to the shared dev DB already). No data migration, no backfill of existing rows, no RLS
  change.
- **Deploy:** rebuild + restart **connector-service** only. capture-service and core-app are
  unchanged — the pipeline already handles the NULL-destination / omitted-key capture shape
  (core inbox uploads do exactly this since V32).
- **Frontend:** rebuild `clients/web` (build verified).
- **Rollback:** code rollback to the pre-task build is safe (V7 is additive — the old code keeps
  working against a nullable column because it always supplied a value).
- **Ops note:** restarts of the dev connector are manual (bootRun) — Docker P1 stack restart
  procedure in memory still applies for the containerized services.
