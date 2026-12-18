# Week 5 — ZIP Bulk Archive Import (PRD §6.7/§6.8/§7/§8.2)

Date: 2026-12-14 · Branch: `develop` (uncommitted) · Live E2E: `scripts/zip-bulk-import-live-e2e.sh`

## 1. Existing functionality discovered (Stage 1 audit)

The F5 bulk channel was already built and is reused here, not recreated:

| Concern | Where | State found |
|---|---|---|
| ZIP staging + limits | `ConnectorStaffController` `importZip`/`finish` + `BulkImportService.importZip` | 512 MB cap (`maxZipBytes`) enforced pre-stage; multipart cap 514 MB; `MaxUploadSizeExceededException` → 413 |
| Chunked upload (>8 MB) | controller `Manifest`/`uploadPart`/`missing`/`finish` | content-addressed chunks, per-part SHA-256, resumable, 24 h retention |
| Durable run + item queue | `BulkImportStore` (V32 tables), stale-claim + `BulkImportDrainRunner` | D-017 crash recovery; resume endpoint re-drives |
| Checksum + dedup | `walkZip` (SHA-256 at walk) + `BulkImportWorker` capture-time cross-check + `firmHasSha256` | content-hash dedup firm-wide; SKIPPED not re-stored |
| Storage-before-commit | `BulkImportWorker.runItem` + `WasabiUploadStorage` | upload → register-and-enqueue in one tx; orphan compensation delete; no capture event when storage fails |
| Provenance | `CaptureHandoff.registerAndEnqueue(originalPath)` | nested folder path kept in `files.original_name` (classification hint) |
| Outbox → Kafka → pipeline | `outbox_events` → core-app `OutboxDispatcher` → `haawks.documents.captured` → capture-service OCR → classification → matching → confidence → filing/review queue | reused Sprint 4 pipeline verbatim; **no separate ZIP pipeline** |
| Reconciliation report | `BulkImportStore.reconciliationReport` + `GET /bulk-imports/{runId}` | counters + failed/skipped item lists + live polling in frontend `RunReport` |
| Two-lane destination (V7) | backfill lane: `clientFileId` optional → unassigned capture | matching-driven backfill already live-verified |
| Frontend | `ArchivePicker` (folder/ZIP, review, path validation), `ZipImportCard` (destination, source label, review modal, start, RunReport) | present |

## 2. What was missing vs §2–§12 (gaps closed this task)

1. **ZIP lane required a client-file destination** (`importZip`/`importStaged`/`importZip`-endpoint took `clientFileId: UUID`, `Manifest.clientFileId: UUID`). §2 allows destination = General Inbox (matching-driven). → Made the destination **optional** across service + controller + chunked manifest, mirroring the V7 backfill lane.
2. **No server-side ZIP Slip / path-traversal / empty-archive rejection.** `walkZip` only deduped entry names. → Added pre-run rejection of `..` segments, absolute (`/`/`\`) and backslash entry names, and of archives with zero file entries. All safe 400s, staged file deleted, no run row.
3. **Corrupt (non-ZIP) byte stream on the direct path** → raw `ZipException` → 500. → Wrapped the walk so a `ZipException` becomes a 400 `Invalid ZIP archive` (the chunked path already did this; now both lanes agree).
4. **Audit line NPE** on a null destination (`clientFileId.toString()`). → `?.` (parity with the backfill audit line).
5. **§8 report fields**: reconciliation report lacked `filed`, `pendingReview`, `startedAt`. → Added, **derived from persisted document state** (`document_filing` FILIED/EXCEPTION; `document_review_queue` PENDING/IN_REVIEW; run `started_at`) — not re-invented. Fail-safe when the tables are absent (H2 test mirror).
6. **Frontend had no General-Inbox destination** and `importZip` hard-required `clientFileId`. → `ZipImportCard` now offers "General inbox (let matching decide each document)"; `connectorApi.importZip` takes `clientFileId: string | null`; `RunReport` shows filed / pending-review (clearly separate from captured).
7. **Inbox selection left "Review import" permanently disabled.** The button gated on `!destination`, but `destination` is `null` for the inbox lane (`INBOX` sentinel → null destination), so the new matching-driven option was unselectable. → Gate changed to the raw select value (`!clientFileId`); inbox now enables Review/Start. Regression covered by `Connections.test.tsx`.

No new confidence thresholds, no auto-approval, no review-queue bypass, no client-identity inference from folder names — all matching/filing rules are the existing Sprint 4 pipeline.

## 3. Root causes of defects

- **Gap 1** — the manual ZIP lane was written pre-V7 (mandatory destination); the matching-driven generalisation only reached `backfill`, not the ZIP lane.
- **Gap 2** — the ZIP walk trusted the archive's entry names (a front-end `ArchivePicker` client-side guard existed, but the server re-drive path and any hand-crafted ZIP bypass it).
- **Gap 3** — the chunked `finish` path mapped `ZipException`→400, but the direct `importZip` path staged the bytes and let `walkZip` throw the raw `ZipException`.
- **Gap 5** — the report was counters-only; §8 wants the downstream filed/pending-review state, which lives in the capture-service-owned `document_filing`/`document_review_queue` tables (same `tenant_common` schema/DB).

## 4. Files changed + why

Backend (connector-service):
- `bulk/BulkImportService.kt` — optional `clientFileId` (`importZip`/`importStaged`), ZIP-Slip/absolute/backslash/empty-arc rejection in `walkZip`, `ZipException`→400 wrap, null-safe audit line.
- `bulk/BulkImportStore.kt` — `Run.startedAt`; `filedCount` (FILIED/EXCEPTION) + `pendingReviewCount` (PENDING/IN_REVIEW) derived from document state, fail-safe; `reconciliationReport` now carries `filed`, `pendingReview`, `startedAt`, `createdAt`.
- `web/ConnectorStaffController.kt` — optional destination on `importZip` endpoint + `Manifest`/`uploadPart`/chunk path (`inbox` segment for unassigned).

Frontend (clients/web):
- `lib/api/connector.ts` — `importZip(file, clientFileId: string|null, …)`; `BulkReport` gains `filed`/`pendingReview`/`startedAt`/`createdAt`.
- `features/connectors/Connections.tsx` — `ZipImportCard` "General inbox" destination + matching-driven copy; "Review import" gate fixed to the raw select value (inbox was unselectable); `RunReport` filed/pending-review counts + review-queue link.
- `features/connectors/Connections.test.tsx` — new inbox-lane regression: destination = "General inbox" + a ZIP enables Review/Start, and `importZip` is called with `clientFileId: null`.

Test infra:
- `schema-h2.sql` — two downstream-state stub tables (`document_filing`, `document_review_queue`) so the report's derived counts work on H2.
- `ConnectorTestSupport.clean` — resets those stub tables.
- `BulkImportServiceTest.kt` — new cases (below).

## 5. DB changes

**No production migration.** `bulk_imports.client_file_id` is already nullable (V7, applied to remote dev). `document_filing`/`document_review_queue` are existing capture-service V5/V6 tables. The H2 **test mirror** gains two additive stub tables only — no prod data touched.

## 6. ZIP upload API endpoint + request format

`POST /api/v1/staff/bulk-imports` (multipart/form-data), JWT Firm Admin.

- `file` — the ZIP (required).
- `clientFileId` — **optional**. Absent → matching-driven (general-inbox) lane; present → manual lane (validated live against this firm's client files).
- `sourceName` — optional source label.

> 8 MB archives go through the chunked `missing` → `part` → `finish` endpoints with the same optional `clientFileId`. Response: `{ importId, report, newDocuments }`. `GET /bulk-imports/{runId}` returns the reconciliation report; `POST /bulk-imports/{runId}/resume` re-drives.

## 7. Actual document-processing lifecycle (matching-driven ZIP)

ZIP → validate/stage (limits, integrity, ZIP-Slip/empty rejection) → durable run + item queue → per item: read bytes → capture-time SHA-256 → firm-wide content-hash dedup (dupes SKIPPED, no second object) → Wasabi upload (before commit) → `files`+`file_versions`+`document_captures`+`outbox` in one tx (unassigned, `client_file_id` NULL, storage under `<tenant>/<firm>/inbox/`) → core-app `OutboxDispatcher` → Kafka `haawks.documents.captured` (payload omits `clientFileId`) → capture-service OCR → text/metadata extraction → classification → client matching → confidence evaluation (strict 0.90 floor; unanchored docs top out ≤ 0.80) → high-confidence single-match auto-files; everything else → **staff review queue** → staff approve / CORRECTED+assign → filing drain places the document (FILIED, or EXCEPTION-safe at the client-file root). No auto-approval by ZIP origin.

## 8. Frontend changes

`ZipImportCard` gains a "General inbox (let matching decide each document)" destination with matching-driven review copy. `RunReport` now displays **Filed** and **Pending review** alongside Captured / Skipped / Failed / Pending (in-flight), and links the review queue — clearly distinguishing upload-completed vs captured vs filed vs pending vs failed.

## 9. Test results (actually executed)

- **connector-service full suite:** 98 tests, 0 failures, 0 errors, 1 skipped. New cases: matching-driven ZIP (unassigned capture, inbox segment, omitted wire key), corrupt ZIP→400, empty-arc→400, ZIP-Slip/absolute/backslash rejection, one-failed-doc-doesn't-stop-the-rest (+ drain recovery + §9 no capture event on storage failure), §8 derived filed/pendingReview/startedAt.
- **capture-service pipeline tests (untouched, re-verified):** matching/confidence/review/filing suites green — the high-conf auto-file, low-conf review-queue, ambiguous, and bulk-assign cases.
- **frontend:** `tsc --noEmit` clean for this task's files (one pre-existing `FirmMedia.tsx` error is unrelated in-progress work); vitest connectors suite 17 passed (incl. the new inbox-lane case "lets the General inbox lane reach the review modal", which drives `importZip` with `clientFileId: null`). (3 pre-existing `FirmRecycleBin` failures are unrelated to this task — the component's confirm-dialog flow vs a one-click test; not introduced here.)

## 10. End-to-end ZIP import verification (live)

`scripts/zip-bulk-import-live-e2e.sh` on real infra (remote PG, Kafka :9094, Wasabi, live OCR capture pipeline, isolated tenants A + B): **45 PASS / 0 FAIL** (run `4f0bdbc6`, tenants `a772baee` / `33f80206`).

Covered, in order: two isolated tenants + a seeded matched client; a valid / corrupt / empty / ZIP-Slip fixture set built from live source PDFs; a matching-driven ZIP import (no `clientFileId`) that captured 3 items unassigned into the inbox lane (nested PDF + image + root PDF), with outbox payloads **omitting** `clientFileId` so the pipeline runs matching; provenance folder path preserved; both OCR-able PDFs formed confidence rows that stayed **UNMATCHED / under the 0.90 floor (nothing auto-filed)**; the invoice enqueued to the staff review queue with the report's `pendingReview` derived live from that queue state; a staff CORRECTED+assign decision that filed it into Acme's DEFAULT file, where the report's `filed` count rose 0 → 1 and `pendingReview` fell 2 → 1 (both state-derived, not claimed); a manual-lane re-import of the same archive that de-duplicated (`captured=0, skipped=3, newDocuments=0`); the corrupt / empty / ZIP-Slip archives each refused with a **400 and zero run rows created**; and cross-tenant isolation (tenant B's report/resume/foreign-client-file calls all 400, tenant B captured nothing).

## 11. Remaining limitations

- **§12 case "interrupted import + resume"** and **"retry without duplicate creation"** are covered by the durable-queue + drain-recovery tests (`resume a partially processed ZIP`, `transient storage failure re-queues…`); a true operator-killed mid-drive + service-restart resume is asserted at the unit level but not exercised by killing the live process.
- The fake-byte PNG entry produces no OCR extraction, so it is intentionally out of scope for the confidence/review-queue counts (real images do extract). This is a fixture artefact, not a capability gap.
- The 3 pre-existing `FirmRecycleBin` vitest failures remain (out of this task's scope).
- The ZIP lane re-uses the existing drain-runner (default OFF) for unattended recovery; request-driven resume is the primary path, as in Sprint 4.
- **Nothing is committed/pushed** (per task constraint). Connector was relaunched locally with the new code for the live leg.

## 12. Follow-up fixes verified this week (2026-12-15)

- **Folder rename/move "Malformed request body" (live 400):** root cause — Spring Boot 4's MVC web layer binds `@RequestBody` with a **Jackson 3** (`tools.jackson`) mapper, but only the Jackson **2** Kotlin module was registered; all-default Kotlin DTOs (e.g. `UpdateFolderRequest`) can't bind without the Jackson 3 module. Fix: `tools.jackson.module:jackson-module-kotlin` dependency + a `jackson3KotlinModule()` bean in `services/core-app` (`JacksonConfig.kt`); regression test `Jackson3KotlinBodyBindingTest` (3/3). Live re-verified on restarted core-app: rename `PUT /client-files/{cf}/folders/{fid} {"name":…}` → 200, move-to-root `{"parentChanged":true,"parentId":null}` → 200, nested subfolder create → 201, delete → 204, and a second all-defaults DTO (`UpdateClientRequest` via `PUT /clients/{id}`) → 200. Isolated probe tenant only; no shared data touched.
- **"Review import" disabled for the General inbox lane:** gate compared `destination` (intentionally `null` for inbox) instead of `clientFileId`; fixed in `Connections.tsx` + regression test (connectors vitest, 17/17 incl. new inbox-lane case).
- **0 KB upload UX:** rejection of empty files is intended; the surface now shows "This file is empty (0 KB) and can't be uploaded." and Retry is offered only for transient errors (`isRetryableUploadError`, `useUploadBatch.test.ts` 4/4).
- **Connector-imported docs show full Drive path + "hashcode":** the `drive/<root>/<folder> [<driveId>]/<name>` string is the connector's intentional provenance envelope — `GoogleDriveSource` builds it, `CaptureHandoff` stores it in `files.original_name` (classification hint; `rename()` also writes `original_name`, so it is the live displayable name). Data untouched by design; display-only fix: `docDisplayName()` (last path segment, `clients/web/src/features/files/components/shared.ts`) now wraps every user-facing name site — File-upload page (`FilesPage`), document preview workspace (title, Details "Original filename", download, viewer titles/alt), `DocDrillRow`/`DocRowMenu`/`ShareLinksModal`, `RenameModal` (prefill + no-op compare vs the display name so an unchanged Drive doc never clobbers the DB provenance path), Firm/Staff dashboards, Media, Recycle Bin, Shared Links, Inbox, Quick Review, Review Queue (list, bulk report, detail, preview iframes/alt), Search, and public Share links page. A direct upload or a renamed doc (no `/` in `original_name`) passes through the helper unchanged. Verified: `drive//root/321 [I4GU…]/Haawks_Technology_Stack.pdf` → `Haawks_Technology_Stack.pdf`; `npx tsc --noEmit` clean (one pre-existing unrelated `FirmMedia.tsx` `folderPath` error remains); touched vitest suites 73/73 green (DocumentPreviewWorkspace, FilesPage, StaffDashboard, FirmDashboard, QuickReview, ReviewQueue, SearchPage, ShareViewPage).

### QA task: SHA-256 content-hash dedup on interactive upload ("different filename, identical content")

**Gap found:** the interactive upload path (`ClientFileService.upload` / `uploadInbox`) only de-duplicated **same `original_name` + same folder + identical SHA-256** (→ conflict). A *different* filename carrying identical bytes created a brand-new document (or a spurious version) — unlike the bulk-import lane, which firm-wide content-dedups via `CaptureHandoff.firmHasSha256` → `SKIPPED CONTENT_ALREADY_CAPTURED`.

**Fix (backend, `services/core-app`):** added a **firm-wide content gate** (`firmHasContent(tenantId, firmId, sha256)` — `SELECT COUNT(1) FROM tenant_common.files WHERE tenant_id/firm_id AND sha256 = … AND deleted_at IS NULL`) that runs **before any Wasabi write** in both `upload` (client-file lane) and `uploadInbox` (general-inbox lane). Any identical content already in the firm → `ConflictException("Duplicate file detected – this file already exists.")` → HTTP **409**, no document, no version, no storage object, no orphan. `deleted_at IS NULL` so soft-deleted files don't block re-uploading their content. The same-name version-bump path is untouched: **same name + different content still bumps a version**.

**Fix (frontend, `clients/web`):** `uploadProblem` now maps the duplicate 409 to a clear permanent message — **"Duplicate file detected – this file already exists."** (never offers Retry). The `useUploadBatch.prepare` pre-check now catches cross-name content duplicates in the current scope (client file folder or inbox) up-front — a same-size file whose SHA-256 matches an existing doc in that scope is refused before the round-trip; the backend firm-wide gate remains authoritative.

**Verified (actually executed):**
- **Backend unit (3 new regression tests):** `ClientFileUploadDownloadTest` "different filename with identical content is refused before any storage write" + "different filename with NEW content still uploads" (proves versioning not regressed); `ClientFileInboxUploadTest` "inbox upload of a different filename with identical content is refused before storage". Both classes green: upload/download **27/0/0**, inbox **13/0/0**; adjacent `DocumentOpsServiceTest` 29/0/0, `DocumentCaptureTest` 8/0/0, `FolderServiceTest` 12/0/0.
- **Frontend:** `npx tsc --noEmit` clean (one pre-existing `FirmMedia.tsx` `folderPath` error, unrelated); `useUploadBatch` 4/4 + `FilesPage`/`SelectFilesModal` 14/14.
- **Live E2E (`scripts/dedup-live-probe.sh`, isolated probe tenant):** **16 PASS / 0 FAIL** against real PG + Wasabi + restarted core-app. Covers: inbox `x.pdf` → 201 v1; inbox same-name re-upload → **409**; inbox **different filename, identical bytes → 409**; client-file `y.pdf` (distinct content) → 201; client-file cross-lane identical-bytes duplicate → **409**; same-name re-upload → **409**; DB confirms exactly 2 live documents, 2 `file_versions` rows (no bump), the duplicated content's SHA-256 on exactly 1 document. No shared firm data touched.

Nothing committed/pushed (per task constraint).
- **Frontend pre-check false-positive fix (audited 2026-12-15):** the cross-filename content pre-check in `useUploadBatch.prepare` originally registered the file's OWN hash into the size-bucket set *before* the membership test, making `sizeShas.has(hash)` always true — any new file that merely shared a byte-size with an existing folder document was wrongly rejected ("Duplicate file detected"), breaking normal same-size uploads. Fixed: the duplicate membership test now runs against the set as it was before this file's own hash is registered (and a missing size bucket is created on registration so within-batch same-content files are caught too). 3 new regression tests in `useUploadBatch.test.ts`: cross-name identical content → refused; **same-size different content → allowed** (the false positive); within-batch duplicate → caught. `useUploadBatch` suite 7/7 green; `tsc` clean (one pre-existing unrelated `FirmMedia.tsx` error). Live probe re-run after the fix: 16/0.
