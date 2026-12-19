# Phase 3 — OCR & Metadata Extraction · Test Cases

**Date:** 2026-12-08
**Scope:** OCR runtime + real extraction (§2–§3), metadata extraction (§4),
connectivity/event payloads (§5), error handling (§6), performance (§7).
Restrictions honoured throughout (§8): no changes to Classification, Client
Matching, Review Queue, Automatic Filing, Search Indexing; no core-app or
identity-service changes; no duplicated OCR pipeline (everything reuses the
existing `OcrClient` → Python hybrid CLI → Tesseract).

---

## A. Real-OCR document matrix (§3 — "compare extracted text with source")

Driven by `ocr/tools/verify.py` (token-level F1 against `ocr/fixtures/expected.json`;
quality gate score ≥ 0.8) and the new `RealOcrPipelineTest`.

| # | Case | Document | Expected | Observed (Tesseract 5.5.0) |
|---|---|---|---|---|
| A1 | Digital PDF | `digital.pdf` (10 p, text layer) | NATIVE_PDF, no OCR subprocess, F1 ≥ 0.8 | ✅ NATIVE_PDF ×10, F1 0.8095, 12 ms |
| A2 | Scanned PDF | `scanned10.pdf` (no text layer) | TESSERACT, F1 ≥ 0.8, verification codes present | ✅ F1 1.0, `REF-0001…0010` present |
| A3 | Low-quality scan | `scanned50.pdf` (100-DPI render) | TESSERACT, still readable | ✅ F1 1.0 |
| A4 | Mixed PDF | `mixed10.pdf` (5 digital + 5 raster) | page-wise routing: 5 native + 5 OCR | ✅ methodCounts {NATIVE_PDF:5, TESSERACT:5}, F1 0.8623 |
| A5 | JPEG | `photo.jpg` | TESSERACT, F1 ≥ 0.8 | ✅ F1 0.9231 |
| A6 | PNG | `photo.png` | TESSERACT, F1 ≥ 0.8 | ✅ F1 1.0 |
| A7 | Multi-page PDF | `scanned50.pdf` (50 p) | per-page text, page-ordered, all 50 | ✅ all 50 pages, F1 1.0 |
| A8 | Rotated image | `rotated90.jpg` (new) | honest failure — NOT silently garbled | ⚠️ TESSERACT SUCCESS but F1 0.0, conf 0.2324 → quality gate FAILS it (out-of-scope rotation, no auto-rotate in config) |
| A9 | Blank page | `blank.pdf` (3 empty) | no invented text | ✅ empty-expected score 1.0 |
| A10 | Corrupt PDF | `corrupt.pdf` | rejected, FAILED | ✅ exit 1, no pages |
| A11 | Invoice (amounts) | `invoice.pdf` | totals/line items survive | ✅ `TOTAL DUE 12342.50`, F1 1.0, conf 0.9256 |
| A12 | DOCX | `report.docx` | NATIVE_DOCX (no OCR) | ✅ F1 1.0, 64 ms |
| A13 | XLSX | `sheet.xlsx` | NATIVE_XLSX (multi-sheet) | ✅ F1 0.9333 |

## B. Metadata extraction (§4 — "extract & validate; null for missing")

`DeterministicMetadataExtractor` (pure, TOTAL_FIELDS=34) run on the **REAL** Tesseract
output of `meta_scanned.pdf`, end-to-end through `RealOcrPipelineTest`:

| # | Field | Ground truth | Extracted | Rule honoured |
|---|---|---|---|---|
| B1 | company name | ACME LEGAL LIMITED | ✅ | label-anchored |
| B2 | client name | HODGES & FERRIS LLP | ✅ | label-anchored |
| B3 | client reference | REF-P3-2026 | ✅ | "OUR REF" label |
| B4 | document date | 2026-03-15 | ✅ | validated ISO date |
| B5 | VAT | GB123456789 | ✅ | GB-format regex |
| B6 | amount | 12342.50 | ✅ | label-anchored ("TOTAL AMOUNT"), not bare digits |
| B7 | currency | GBP | ✅ | symbol/word detection |
| B8 | financial year | 2025-26 | ✅ → 2025-2026 | normalised to start–end |
| B9 | tax period | Q1 | ✅ | labelled |
| B10 | address | 1200 HARBOR STREET | ✅ | address block |
| B11 | company reg. no. | *(absent)* | ✅ null | **no invention** |
| B12 | phones | *(absent)* | ✅ [] | **no invention** |
| B13 | postcode | SW1A 1AA (OCR garbles to SWI1A 1AA) | not matched → absent | original OCR value preserved, not silently corrected |

Unit level: `DeterministicMetadataExtractorTest` (24 tests) — including invalid calendar
date rejected (2026-02-31), bare digit run NOT treated as money, conflicting candidates
flagged (not picked), blank text → 0 fields, truncation at the 2 M cap, determinism.

## C. Connectivity & event payloads (§5)

`RealOcrPipelineTest` (embedded Kafka, real OCR, real DB rows) + `OcrCompletedPipelineE2ETest`:

| # | Chain step | Evidence |
|---|---|---|
| C1 | Capture job → OCR | `service.handle(DOCUMENT_CAPTURED)` → job PROCESSED, `extraction_results` row SUCCESS/TESSERACT |
| C2 | OCR → extracted text persisted | `extraction_results.combinedText` = real Tesseract text (`12342.50`, `ACME LEGAL LIMITED` present) |
| C3 | Text → metadata extraction | `document_metadata` row EXTRACTED, written **by the pipeline's own event** (`ocrEventId=ev-ph3-real`), not a hand-built payload |
| C4 | Metadata persisted (existing model) | `document_metadata.metadata` JSONB = the 34-field `DocumentMetadata`; provenance JSONB = provider/model/pages/confidence |
| C5 | `OCR_COMPLETED` published (P0-2 gate) | `nexora.capture.ocr-completed-publish-enabled=true` → event on the embedded broker carrying the stored text + provenance |
| C6 | `METADATA_EXTRACTED` pointer published | `nexora.capture.metadata-publish-enabled=true` → pointer event on the wire, `status=EXTRACTED`, `companyName` set, no payload bloat |
| C7 | No incomplete/invalid metadata events | pointer only emitted after a persisted EXTRACTED row; FAILED results NEVER announced as OCR_COMPLETED (`OcrCompletedPublisherTest` "FAILED … never announced") |

## D. Error handling (§6 — "verify retry and recovery")

| # | Case | Mechanism | Evidence |
|---|---|---|---|
| D1 | Corrupt PDF | CLI → FAILED (no pages) → terminal `OCR_FAILED` | verify A10; `OcrExtractionStepTest` "FAILED extraction is terminal" |
| D2 | Unsupported format | magic-byte → `unsupported file type` → FAILED/terminal | CLI run on a random blob: exit 1, status FAILED, `errors:[unsupported file type: 'bogus.xyz']` |
| D3 | OCR engine unavailable | `TESSERACT_BIN` absent → CLI FAILED (or OcrClient null) → **retryable** re-queue | CLI run: exit 1 status FAILED; `OcrExtractionStepTest` "missing toolchain → Unavailable (re-queueable)" |
| D4 | Timeout (page / whole doc) | `OCR_PAGE_TIMEOUT_S` + `OCR_DOCUMENT_TIMEOUT_S` + mtime cancel file | `OcrClient` per-doc budget; cancel flag yields PARTIAL |
| D5 | Missing language data | `OCR_LANGS=hin` (no traineddata) → FAILED, no pages | CLI run: exit 1, status FAILED |
| D6 | Empty extraction | blank page → no text → metadata PENDING (re-drainable), not FAILED | verify A9; `MetadataExtractionPipelineTest` "no event text → PENDING" |
| D7 | DB failure / ownership | ownership re-check fails closed (cross-tenant/cross-firm refused) | `MetadataExtractionPipelineTest` "cross-firm cannot read/write"; "cross-tenant refused at store boundary" |
| D8 | Duplicate processing | UNIQUE (tenant,event) + `existsForEvent` guard → idempotent no-op, no re-OCR | `OcrExtractionStepTest` "existing result → Stored without re-running"; `OcrExtractionStoreTest` "second store is no-op"; `OcrCompletedPipelineE2ETest` "re-delivered event → exactly one OCR event" |
| D9 | Worker restart / crash | `CaptureJobDrainRunner` claims stale PROCESSING jobs, re-drives to PROCESSED | `DrainRunnerIntegrationTest` "stale PROCESSING row reclaimed and finished"; "healthy in-flight NOT stolen" |

## E. Performance (§7 — "no unfounded 100-page claim")

| # | Case | Measured by | Note |
|---|---|---|---|
| E1 | Per-document wall time, per-page ms, peak RSS | `ocr/tools/bench.py` + `ocr/tools/bench100.py` (real) | numbers land in the implementation report §7 from `bench-100-report.json` — **never assumed** |
| E2 | 100-page document (large100.pdf) | targeted run at 300 & 100 DPI | the 5–10 s target is only claimed if the benchmark actually shows it — it does **not**: measured 930 s at 300-DPI contended (4-core dev host), ~2.7 min at 100-DPI where the fixture's small text drops out of OCR (5/5 markers at 300-DPI vs 0/5 at 100-DPI) |
| E3 | Memory stays flat per page | bounded `OCR_WORKERS` page pool | peak RSS of tesseract children measured in bench, bounded regardless of page count |
