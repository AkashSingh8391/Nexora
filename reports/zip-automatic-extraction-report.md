# ZIP Bulk-Import Format Gate — Final Verification Report

Date: 2026-12-15 · Branch `develop` · uncommitted · Live E2E tenant: see §9
Task: *Implement Automatic ZIP Extraction and Individual Document OCR Processing*

## 1. Root cause (why directly-uploaded ZIPs showed "OCR failed")

A ZIP uploaded as a **single document** (General Inbox channel) lands in the
capture pipeline as one document. `services/capture-service/ocr/hybrid.py`
`detect_file_type()` classifies the container bytes: `PK\x03\x04` is accepted
**only** for `.docx` / `.xlsx` ("a bare .zip is out of scope"), so a `.zip`
returns `"unknown"` → `"unsupported file type"` → extraction terminal-FAILED
(no text → no classification row → no matching → never enqueued to the review
queue). Live `tenant_common.extraction_results` rows prove it:
`sample_upload_test_files.zip` and `Vomin_Account_Statement_Viyam_SAMPLE.zip`
→ `FAILED | unknown | ["unsupported file type: '…zip'"]`.

The **bulk channel** (`POST /api/v1/staff/bulk-imports`) already extracted
inner documents and pushed each through `CaptureHandoff` → outbox
`document.captured` → Kafka → the OCR/classification/matching pipeline. What
was missing (and what this change adds): the inner **unsupported** members
(exe/txt/nested bare .zip) were queued with a real content hash and would
have been captured as documents that then OCR-failed terminally — the exact
inbox symptom, one level down.

## 2. Files modified

| File | Change |
|---|---|
| `services/connector-service/.../bulk/BulkFormatSupport.kt` (new) | Signature-first format gate (pdf / image / docx / xlsx supported; bare .zip, .exe, .txt, .xls, .pptx… unsupported). `detect`, `mimeOf`, `skipReason` (`UNSUPPORTED_FORMAT:` prefix), `REASON_PREFIX`. |
| `services/connector-service/.../bulk/BulkImportService.kt` | `walkZip`: encrypted pre-scan (ZipFile `getInputStream` probe — "password" → 400 IAE "Encrypted ZIP entry"); per-entry decoded cap `maxEntryBytes` (512MB), total `maxTotalExtractedBytes` (4GB), entry count `maxArchiveEntries` (10 000) — enforced **before** any run row exists; each item's mime detected from its own 16 head bytes; unsupported items queued with `sha256="UNSUPPORTED"`, `mimeType=null`. Existing ZIP-slip / absolute / duplicate-entry checks preserved. |
| `services/connector-service/.../bulk/BulkImportWorker.kt` | `runItem`: `item.sha256 == "UNSUPPORTED"` → terminal `SKIPPED` with `BulkFormatSupport.skipReason(fileName)` **before** checksum / de-dup / storage / handoff — unsupported members are never stored, never pushed to OCR; siblings proceed. |
| `services/connector-service/.../bulk/BulkImportStore.kt` | §8 report: `unsupported` (SKIPPED + `last_error LIKE 'UNSUPPORTED_FORMAT%'`), `ocrCompleted` (`extraction_results` SUCCESS/PARTIAL), `classificationCompleted` (`document_classification` CLASSIFIED) — fail-safe `downstreamCount` (missing table → 0). |
| `services/connector-service/.../config/ConnectorProperties.kt` | New props `maxEntryBytes`, `maxTotalExtractedBytes`, `maxArchiveEntries`. |
| `services/connector-service/src/test/resources/schema-h2.sql` | Test-mirror stubs for `extraction_results` / `document_classification`. |
| `services/connector-service/src/test/.../BulkImportServiceTest.kt` | 11 new tests (mixed-format detection + mime; .exe skip w/ siblings; signature-over-extension; bare-zip container skip; per-entry / total / entry-count cap rejections; de-dup + same-basename-nested; digital + scanned; reconciliation fields; …). Suite: **109/0/0 (1 skipped)**. |
| `clients/web/src/lib/api/connector.ts` | `BulkReport` + optional `ocrCompleted / classificationCompleted / unsupported` (backward-compatible). |
| `clients/web/src/features/connectors/Connections.tsx` | "Unsupported (skipped)" chip + "OCR completed on X · classified Y of Z captured documents" line on the run report card. No redesign. Frontend: vitest connectors+workspace **71/0**, tsc clean (only the pre-existing `FirmMedia.tsx` error). |
| `scripts/zip-format-gate-live-e2e.sh` (new) | Live E2E for this capability (§9). |

## 3. Architecture / flow (unchanged pipeline, gated at the edges)

```
ZIP upload → stage → walkZip
   ├─ encrypted? → 400 (no run)
   ├─ bomb caps? → 400 (no run)
   └─ per item: signature-first detect (BulkFormatSupport)
        ├─ supported → QueuedItem(sha256=hex, mimeType) → worker → storage →
        │   CaptureHandoff (files + document_captures + outbox, 1 tx)
        │   → Kafka → capture-service: OCR → metadata → classification
        │   → matching → confidence gate (0.90 floor, unchanged)
        │   → auto-file (match-dominant ≥0.90) or review queue (PENDING)
        └─ unsupported → QueuedItem(sha256="UNSUPPORTED", mimeType=null)
            → worker terminal-SKIPPED ("UNSUPPORTED_FORMAT: … clear reason"),
            never stored, never sent to OCR; siblings proceed
Reconciliation report (GET /bulk-imports/{runId}):
   … existing counts + unsupported + ocrCompleted + classificationCompleted
```

No new OCR engine; no new confidence thresholds; Review Queue untouched —
the gate only decides which bulk members **enter** the existing pipeline.

## 4. Database changes

**None in production.** Reuses existing `bulk_imports` / `bulk_import_items`
(the `sha256 VARCHAR(64)` column carries the `UNSUPPORTED` marker).
Only the H2 test mirror gained two stub tables.

## 5. API changes

`POST /staff/bulk-imports` and `GET /staff/bulk-imports/{runId}`: identical
auth, tenant isolation and contract; **additive** report fields
(`unsupported`, `ocrCompleted`, `classificationCompleted`) only. Frontend
consumes them as optional.

## 6. Security validations

ZIP-slip (`..`), absolute paths, non-portable `\` paths, duplicate entries —
all pre-existing, kept. New: encrypted-archive pre-scan (400 before any
queue), 10 000-entry cap, 512 MB per-entry decoded cap, 4 GB total-extraction
cap (zip-bomb guards), signature-first detection (never extension-only),
unsupported members never stored / never OCR'd.

## 7. Test cases executed

- **Connector service full suite (H2)**: `./gradlew :services:connector-service:test --rerun` → **109 tests / 0 failures / 0 errors / 1 skipped**, BUILD SUCCESSFUL. BulkImportServiceTest alone: 28 tests incl. the 11 new format-gate / cap / bomb / de-dup tests.
- **Capture service (regression — Sprint 4/5 preserved)**: `./gradlew :services:capture-service:test --rerun` → **354 tests / 0 failures / 0 errors / 3 skipped**, BUILD SUCCESSFUL.
- **Frontend**: vitest `connectors` + `workspace` **71/71**; `tsc --noEmit` clean except the pre-existing `FirmMedia.tsx` error (unrelated, committed at e8928b4).
- **Live E2E**: `scripts/zip-format-gate-live-e2e.sh` — §9.

## 8. PASS/FAIL results (actual runs only)

- Connector 109/0/0 (1 skip) ✅ · Capture 354/0/0 (3 skips) ✅ · Frontend 71/71 + tsc ✅
- **Live E2E clean run: `scripts/zip-format-gate-live-e2e.sh` → 35 PASS / 0 FAIL** ✅
  (the very first run had 4 script-side assertion bugs — J vs JN falsy-zero,
  `run_id` vs the real column `import_id`, over-strict poll on
  `classificationCompleted` which stays 0 by design in the matching lane; the
  feature's own HTTP report and live DB were correct from run 1. Script fixed,
  re-run clean.)

## 9. End-to-end ZIP processing evidence (live, isolated tenant)

**Clean run: `bash scripts/zip-format-gate-live-e2e.sh` → 35 PASS / 0 FAIL**
(tenant `4afe72ba-bb8f-42b2-8102-388329dbfc1b`,
runs `c8c41ec9…/e2ee5a55…`), mixed archive = 1 real 26 MB PDF +
`readme.txt` + `tool.exe` + nested bare `archive.zip`:

- HTTP report: `total=4, captured=1, skipped=3, unsupported=3, failed=0,
  status=COMPLETED` ✅
- DB ground truth (`bulk_import_items`, column `import_id`): `CAPTURED|1` +
  `SKIPPED|3`; skip reasons `UNSUPPORTED_FORMAT: 'archive.zip' is a ZIP
  container — …`, `'readme.txt' is not a supported document (…)`,
  `'tool.exe' …` ✅
- `files` rows for the tenant = **1** (the PDF only); outbox
  `document.captured` = 1 — the 3 unsupported members created no documents
  and were never pushed to OCR ✅
- Pipeline: `extraction_results` SUCCESS for the PDF, `document_confidence`
  `UNMATCHED` (< 0.90 floor → never auto-filed) → **reached the staff review
  queue**; `report.filed = 0` (the lane never pre-approves) ✅
- §8 downstream fields at rest: `ocrCompleted=1 classificationCompleted=0
  unsupported=3` (classification stays 0 by design in the matching lane) ✅
- Re-import of the same archive: `captured=0 / skipped=4` (1
  `CONTENT_ALREADY_CAPTURED` + 3 `UNSUPPORTED`) — de-dup holds, unsupported
  persists ✅
- Safety: encrypted archive → 400 `Invalid ZIP archive: invalid CEN header
  (encrypted entry)`; 10 001-entry bomb → 400 `Archive exceeds the 10000-file
  import limit`; both create **no** run row ✅

## 10. Limitations (honest)

- Encrypted-archive guard: live 400 proven (§9: `Invalid ZIP archive:
  invalid CEN header (encrypted entry)`); **no automated unit test** — the
  JDK can't author a PKZIP-encrypted archive in-JVM, and hand-rolled
  central-directory fixtures were judged too fragile. The rejection is a
  clean 400 with no run created, but the message is the generic invalid-
  archive one, not the friendlier "encrypted entry" text (the friendly
  branch fires when `ZipFile` opens but the member is unreadable).
- Nested bare `.zip` members are **skipped, not recursively unpacked** —
  by design ("do not send the original ZIP file directly to the OCR
  extractor"); the user re-imports the inner archive.
- Bulk channel only: a directly single-uploaded `.txt` still goes through
  the pipeline and OCR-fails as before (that channel is unchanged, as
  instructed).
- `x.pdf` / `y.pdf` inbox "OCR failed / no last_error" rows are a separate
  pre-existing blank-PDF issue (noted, not touched).
- No commit / push performed (standing constraint).
