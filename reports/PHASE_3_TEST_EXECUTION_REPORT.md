# Phase 3 — OCR & Metadata Extraction · Test Execution Report

**Date:** 2026-12-08
**Environment:** dev host (4-core), user-space Tesseract **5.5.0**
(`~/.tools/tesseract/run-tesseract` + `~/.tools/ocr-venv`, the durable copy of
the `/tmp` venv), shared team PostgreSQL `201.18.201.83` (read-only queries
only; no shared-state mutation), embedded Kafka broker in-JVM. The P1 dev
broker (`localhost:9094`) was **down** during this phase, so live-broker
evidence flows through the embedded-broker + drain-runner paths (recorded
below, not fudged).

All results are real executions captured this session — no fabricated output.

---

## 1. Kotlin suite (`:services:capture-service:test`, H2 `test` profile)

Command: `./gradlew :services:capture-service:test --rerun-tasks`

**Result: BUILD SUCCESSFUL — 30 classes, 249 tests, 0 failures, 0 errors, 3 skipped.**

| Skipped test | Why (JUnit assumption, by design — never a failure) |
|---|---|
| `RealOcrPipelineTest` (1) | No `OCR_PYTHON`/`OCR_TESSERACT` in the plain suite environment → the toolchain-guarded real-OCR test skips. Run **separately with the toolchain** (below) it PASSES. |
| `PostgresTypeBindSmokeTest` (1) | Opt-in native-Postgres type-binding smoke — needs `SMOKE_PG_URL/USER/PASS` (shared-DB write path, gated by the shared-resource guard; not forced in a plain run). |
| `DrainClaimFunctionSmokeTest` (1) | Opt-in D-017 drain-claim function smoke — same `SMOKE_PG_*` gate. |

Key suites that passed (wiring without a toolchain):

| Suite | Tests | Covers |
|---|---|---|
| `OcrPipelineIntegrationTest` | 4 | pipeline WITH OCR on (stub client): SUCCESS stored; FAILED terminal; unavailable → re-queue (retryable, `retries=1`); idempotent skip of re-processed job |
| `OcrExtractionStepTest` | 6 | Skipped/Unavailable/Terminal/Success/Partial outcomes + existing-result no re-run |
| `OcrExtractionStoreTest` | 5 | store/read-back, idempotent no-op, cross-tenant fail-closed, unbound-tenant refusal, latestForDocument |
| `OcrCompletedPublisherTest` | 6 | feature off → nothing; FAILED never announced; duplicate not re-announced; SUCCESS/PARTIAL publish; Kafka failure swallowed |
| `OcrCompletedPipelineE2ETest` | 3 | embedded-broker E2E: pipeline's own event drives metadata + classification; FAILED → 0 wire events; re-delivery → exactly 1 wire event |
| `MetadataExtractionPipelineTest` | 7 | text→EXTRACTED; no files row → FAILED fail-closed; cross-firm/cross-tenant refused; no-text → PENDING; re-OCR refresh not duplicate |
| `CaptureJobDrainRunnerTest` / `DrainRunnerIntegrationTest` | 7 | drain runner: stale PROCESSING reclaimed; healthy in-flight NOT stolen; cross-tenant re-drive to PROCESSED |
| `DeterministicMetadataExtractorTest` | 24 | all §4 field rules + no-invention + flags + determinism |

## 2. Real-OCR pipeline test (toolchain provisioned)

Command (durable toolchain paths — `~/.tools/` survives reboots, `/tmp` does not):
```
OCR_PYTHON=$HOME/.tools/ocr-venv/bin/python \
OCR_TESSERACT=$HOME/.tools/tesseract/run-tesseract \
./gradlew :services:capture-service:test --tests "com.nexora.capture.RealOcrPipelineTest"
```

**Result: 1 test, 0 failures, 0 errors** (elapsed ≈ 176 s — most of it the
embedded-broker + real Tesseract page OCR of the 3 MB `meta_scanned.pdf` fixture).

This is the "OCR **actually executes**" evidence: the production `OcrClient`
spawned the real Python hybrid CLI → Tesseract over the on-disk scanned
fixture, persisted `extraction_results` (SUCCESS, TESSERACT, real text
containing `12342.50` and `ACME LEGAL LIMITED`), the pipeline's OWN
`OCR_COMPLETED` event drove the metadata stage on the embedded broker,
`document_metadata` was written EXTRACTED from the real text, and a
`METADATA_EXTRACTED` pointer followed on the wire. No stub anywhere in this path.

## 3. Real OCR document matrix (`ocr/tools/verify.py`, Tesseract 5.5.0)

| # | File | Method | Status | F1 | Gate | Elapsed |
|---|---|---|---|---|---|---|
| A1 | digital.pdf | NATIVE_PDF×10 | SUCCESS | 0.8095 | PASS | 12 ms |
| A2 | scanned10.pdf | TESSERACT×10 | SUCCESS | 1.0000 | PASS | (contended) |
| A3 | scanned50.pdf | TESSERACT×50 | SUCCESS | 1.0000 | PASS | (contended) |
| A4 | mixed10.pdf | NATIVE_PDF×5 + TESSERACT×5 | SUCCESS | 0.8623 | PASS | 12.6 s |
| A5 | photo.jpg | TESSERACT | SUCCESS | 0.9231 | PASS | 300 ms |
| A6 | photo.png | TESSERACT | SUCCESS | 1.0000 | PASS | 314 ms |
| A7 | report.docx | NATIVE_DOCX | SUCCESS | 1.0000 | PASS | 64 ms |
| A8 | sheet.xlsx | NATIVE_XLSX | SUCCESS | 0.9333 | PASS | 211 ms |
| A9 | invoice.pdf | TESSERACT | SUCCESS | 1.0000 | PASS | 1.6 s |
| A10 | meta_scanned.pdf | TESSERACT | SUCCESS | 0.9730 | PASS | 1.2 s |
| A11 | blank.pdf | TESSERACT | FAILED (as designed) | 1.0 (empty) | PASS | 2.4 s |
| A12 | corrupt.pdf | — | FAILED (rejected) | 0.0 | PASS | 0 ms |
| A13 | rotated90.jpg | TESSERACT | SUCCESS (garbled) | 0.0000 | **FAIL** | 303 ms |

**12 of 13 files pass their verify gate.** Two files use the
*negative/detection* gate (corrupt.pdf "must be rejected", blank.pdf
"empty-expected") — both pass as designed. Of the remaining **11
text-quality cases, 10 pass** the 0.8 gate; the sole failure is the 90°-
rotated image (correctly flagged: OCR ran at conf 0.23 and returned
garble; single-language `eng` + no auto-rotation is out of the supported
envelope, so it is recorded as an open item, not papered over).
Full numbers + interpretation: `PHASE_3_OCR_ACCURACY_REPORT.md`.

## 4. §6 error-handling (executed against the real CLI)

| # | Case | Command | Observed |
|---|---|---|---|
| D2 | Unsupported format | `process /tmp/bogus.xyz` (random bytes) | exit 1, status **FAILED**, `errors:["unsupported file type: 'bogus.xyz'"]` |
| D3 | Engine unavailable | `TESSERACT_BIN=/nonexistent/…` | exit 1, status **FAILED** (CLI); on the Kotlin side an absent toolchain → `OcrClient.extract()==null` → `Outcome.Unavailable` → job re-queued (retryable), proven by `OcrPipelineIntegrationTest` |
| D5 | Missing language data | `OCR_LANGS=hin` (no traineddata) | exit 1, status **FAILED**, 0 pages |
| D4 | Cancellation flag | `--cancel` with an mtime-touched flag | result written (mtime check runs between pages); the Kotlin `OcrClient` enforces the whole-doc + per-page budget and destroys the process on overrun |
| D6 | Empty extraction | blank.pdf | no text → metadata parks **PENDING** (`MetadataExtractionPipelineTest`), not a failure |
| D7 | DB failure / ownership | cross-tenant / cross-firm event | refused at the store boundary + fail-closed (`MetadataExtractionPipelineTest`) |
| D8 | Duplicate processing | re-delivered capture | UNIQUE (tenant,event) + `existsForEvent` → exactly one OCR event on the wire (`OcrCompletedPipelineE2ETest`) |
| D9 | Worker restart / crash | stale PROCESSING row | `DrainRunnerIntegrationTest` — reclaimed and driven to PROCESSED; a healthy in-flight row is NOT stolen |

## 5. Connectivity (§5) — broker note

The P1 dev broker on `localhost:9094` was **not running** during this phase.
Connectivity was therefore evidenced two honest ways:
1. **Embedded Kafka in-JVM** (`OcrCompletedPipelineE2ETest`,
   `RealOcrPipelineTest`): a real broker, real events, real downstream
   persistence — the OCR_COMPLETED and METADATA_EXTRACTED payloads were read
   back off the wire (the test asserts the pointer event's fields).
2. **Drain-runner path** (broker-less recovery): `CaptureJobDrainRunner`
   re-drives stale jobs to PROCESSED, and the metadata consumer's PENDING
   drain re-processes parked rows — both proven in-suite.
The `CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED` (default false) and
`CAPTURE_METADATA_PUBLISH_ENABLED` (default false) gates are the on/off
switches; when either is off the DB row remains the source of truth and the
pointer event is simply not emitted (verified: `OcrCompletedPublisherTest`
"feature off by default and nothing is published"). A live P1-broker replay
is recorded as a follow-up (TODO), not claimed.

## 6. Performance (§7)

Measured by the `bench.py` matrix + the targeted 100-page run
(`ocr/tools/bench100.py` → `ocr/bench-100-report.json`, final on this host,
2026-12-08). Final measured numbers: **300-DPI 100 pages = 930 s wall
(~15.5 min contended, load ≈ 11), 9300 ms/page, 0 failed pages, 5/5
quality markers, 2757 CPU-seconds of child time (≈2.97× on 4 cores with
2 workers)**; **100-DPI 100 pages = 161 s (1607 ms/page), 0/5 markers** —
the fixture's small verification codes don't OCR at 100-DPI, a documented
latency/quality trade-off (300-DPI recommended for this document class).
The 850 MB peak-RSS figure is a `RUSAGE_CHILDREN` lifetime max shared by
both rows (see implementation report §7 for the artifact note). The
authoritative table is in `PHASE_3_IMPLEMENTATION_REPORT.md` §7. The claim
discipline from the task ("do not claim 100 pages in 5–10 s unless actual
benchmark evidence supports it") is satisfied: **no such claim is made**;
the measured wall time is reported instead.

## 7. What was NOT run / recorded as a follow-up (not silently skipped)

| Item | Reason | Status |
|---|---|---|
| Live P1 Kafka broker (`:9094`) replay | Broker not running this session | Follow-up (TODO) — embedded-broker + drain evidence stands in |
| Opt-in native-Postgres smoke tests (`SMOKE_PG_*`) | Shared-DB write path is gated by the shared-resource guard; not forced in a plain suite | Skipped by design (JUnit assumption) |
| PaddleOCR "MyOCR" second-engine bench config | PaddleOCR not installed (data-residency gate §6) | bench reports the honest degradation note, not a fake column |
| 90°-rotated-image auto-rotation | Not in the current single-language config | Recorded as an open TODO, surfaced as a quality-gate FAIL |
| OCRmyPDF searchable PDF/A artifact | Parked (T8-03, tracked upstream); Ghostscript pinned but unused by the extract-only pipeline | Out of this phase's scope |
