# Phase 3 — OCR & Metadata Extraction · Implementation Report

**Date:** 2026-12-08
**Position:** The OCR + metadata pipeline was **already complete but dormant**
on this host (no Tesseract, no Python deps). Per the task's "audit first,
implement only missing functionality" rule, this phase provisioned the
runtime (user-space Tesseract 5.5.0 + Python venv, both under the gitignored
`.tools/` / `~/.tools/` convention), added the two missing §3/§4 test
fixtures + one real-OCR pipeline test, and executed the full evidence matrix.
**No OCR pipeline was duplicated; no Classification / Matching / Review Queue /
Filing / Indexing logic was touched; core-app and identity-service are
untouched.**

---

## 1. Audit — what already existed (§1)

| Component | Where | Verdict |
|---|---|---|
| Hybrid OCR orchestrator | `ocr/hybrid.py` | Present. PDF → native text-layer probe (≥20 chars @ conf ≥0.40 → NATIVE_PDF) else render@DPI → Tesseract; JPG/PNG → OpenCV preprocess → Tesseract; DOCX/XLSX → native. Bounded page pool, per-page + whole-doc timeout, mtime cancel file. |
| Tesseract engine | `ocr/engine.py` (`TesseractCliEngine`) | Present. TSV parse, mean word confidence; binary resolved via `TESSERACT_BIN` env or PATH. |
| Second engine ("MyOCR" slot) | `ocr/engine.py` (`get_fallback_engine`) | Present but **OFF by default** (`OCR_FALLBACK=0`): PaddleOCR local backend, lazy-imported, gated on install. The remote-API MyOCR path was **not assumed to exist and no API was invented** (data-residency gate §6; PaddleOCR is commented out of `requirements.txt`). `requirements.txt` documents the gate. |
| OCR CLI surface | `ocr/ocr_service.py` | Present. `process <in> <out.json> [--dpi --workers --langs --fallback --cancel]`, exit 0/1/2, logs to stderr only. |
| Metadata extraction | `extractor/MetadataExtraction.kt` (`DeterministicMetadataExtractor`) | Present. Pure, 34 fields, label-anchored amounts, no-invention rules, null-for-missing, date/amount validation, evidence in `raw` + `flags`, TEXT_TRUNCATED at 2M. |
| Kafka events | `OcrCompletedPublisher.kt`, `OcrMetadataExtractionService.kt` | Present. `OCR_COMPLETED` (P0-2, publish-after-persist, FAILED/duplicate suppressed, soft-fail) and `METADATA_EXTRACTED` pointer (small, pointer-not-payload, optional). |
| DB persistence | `ExtractionResultStore` (V4 `extraction_results`), `DocumentMetadataStore` (V2 `document_metadata`, latest-wins upsert) | Present. Tenant-scoped, idempotent. |
| Processing job integration | `DocumentCaptureProcessingService` + `OcrExtractionStep` + `CaptureJobDrainRunner` | Present. `DOCUMENT_CAPTURED` → dedupe → claim → fetch → sha → OCR step → persist → publish → PROCESSED/FAILED/requeue; drain runner recovers stale jobs **without a broker**. |
| Docker config | `ocr/Dockerfile` | Present and consistent: Python 3.14-trixie, **Tesseract 5.5.0 pinned** (5.4.0 excluded per OCRmyPDF regression note), build-time `tesseract --version` assertion, non-root user, `--network none` residency wiring. Ghostscript pinned for the parked PDF/A artifact step (T8-03), unused by the extract-only pipeline. |
| Quality/perf tooling | `ocr/tools/verify.py`, `bench.py`, `make_fixtures.py`, fixtures + `expected.json` | Present (this phase extended the fixture set, §3 below). |

**Root cause of "dormant":** the host had no Tesseract and no venv with
PyMuPDF/OpenCV/python-docx/openpyxl, so `OcrClient.extract()` returned
`null` → every job would have been `OCR_UNAVAILABLE` (retryable) forever.
The fix is a **runtime provision, not a code change**.

## 2. OCR Runtime — enabled in dev/test after confirming dependencies (§2)

Provisioned and verified on this host (all under gitignored `.tools/`/`~/.tools/`):

- **Tesseract 5.5.0** — user-space build in `~/.tools/tesseract/prefix`;
  the wrapper `~/.tools/tesseract/run-tesseract` sets `LD_LIBRARY_PATH`
  (libtesseract5 + libleptonica live in the prefix) and injects
  `--tessdata-dir` (the distro binary has `/usr/share/tesseract-ocr` baked in).
  Verified: `--version` → `tesseract 5.5.0`, `--list-langs` → `eng`.
- **Python 3.14 venv** — PyMuPDF, opencv-python-headless, Pillow,
  python-docx, openpyxl installed; verified importable. Made durable at
  `~/.tools/ocr-venv` (a copy of the working `/tmp` venv, which does not
  survive reboots).
- **Enablement (dev/test):** OCR is now enabled for this dev host via the
  **gitignored** `services/capture-service/.env` (the `bootRun` dotenv
  loader layers it over the root `.env`; real OS env vars always win):
  `OCR_ENABLED=true`, `OCR_PYTHON=~/.tools/ocr-venv/bin/python`,
  `OCR_TESSERACT=~/.tools/tesseract/run-tesseract`, `OCR_FALLBACK=false`,
  and the two event-chain gates ON in dev
  (`CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED=true`,
  `CAPTURE_METADATA_PUBLISH_ENABLED=true`). Dependencies were confirmed
  before enabling (Tesseract 5.5.0 + the venv both importable, same
  Tesseract version the Dockerfile pins). The production path (Docker
  image) sets `OCR_PYTHON` unset → `python3` and
  `TESSERACT_BIN=/usr/bin/tesseract`, both provisioned by the pinned
  Dockerfile. The test path (`RealOcrPipelineTest`) reads the same
  `OCR_PYTHON`/`OCR_TESSERACT` vars; without them it self-skips.
- **Timeout + memory handling confirmed in code:** per-page
  `OCR_PAGE_TIMEOUT_S` (default 120), whole-doc `OCR_DOCUMENT_TIMEOUT_S`
  (default 1800, the Kotlin `OcrClient` waits `2×` that budget then
  destroys the process → retryable re-queue), bounded `OCR_WORKERS`
  (default 2) page pool (page-image buffers stay flat regardless of
  document length), mtime cancel file between pages.
- **MyOCR:** confirmed absent by design (fallback OFF, residency gate). No
  invented endpoints. The bench reports this honestly ("second engine not
  installed" degradation note) rather than a fake column.

## 3. Implemented (only what was actually missing)

| Item | Change |
|---|---|
| Two missing §3/§4 fixtures | `make_fixtures.py` gains `rotated90.jpg` (90°-rotated image — the spec's "rotated image" case) and `meta_scanned.pdf` (a rendered no-text-layer page carrying every §4 metadata label — the real-OCR pipeline test's ground-truth document). Both are generated into `ocr/fixtures` (gitignored, reproducible via the tool) and recorded in `expected.json`. |
| Real-OCR pipeline test | New `RealOcrPipelineTest` — the `OcrClient` bean is the **production class** (no stub) over the embedded-Kafka + H2 pipeline: `DOCUMENT_CAPTURED` → real Tesseract OCR of the on-disk fixture → `extraction_results` → the pipeline's OWN `OCR_COMPLETED` → metadata EXTRACTED from the real text → `METADATA_EXTRACTED` pointer read back off the wire. **Toolchain-guarded:** a JUnit assumption skips it (with an explanatory message) when `OCR_PYTHON`/tesseract/fixture are absent, so the suite stays green on hosts without the toolchain and the test never fabricates an OCR run. |
| Fixture generator + verifier extensions | No changes to `verify.py`/`bench.py` — they already cover the extended set (the new files pick up automatically). |

**Not changed:** `OcrClient`, `OcrExtractionStep`, `OcrCompletedPublisher`,
`OcrMetadataExtractionService`, `DeterministicMetadataExtractor`, event
contracts, migrations, classification / matching / confidence / filing /
review-queue code, core-app, identity-service.

## 4. Metadata extraction (§4)

- Extraction is **deterministic and pure** (same text → same result;
  memoisable per text-sha256 — the store persists `text_sha256`).
- **No-invention rule verified end-to-end:** the real-OCR run on
  `meta_scanned.pdf` extracted every labelled field (company name, client
  name, client ref, document date, VAT, currency, total amount, financial
  year, tax period, address) and left company-registration-number / phones /
  emails **null/empty** because the source document does not contain them.
- **Original values preserved:** normalised forms keep the raw original in
  `raw` (e.g. `financialYear` 2025-26 → `2025-2026` with the original kept);
  the OCR artefact `SWI1A 1AA` (for `SW1A 1AA`) was preserved as extracted,
  not silently corrected.
- **Dates validated** (invalid calendar dates rejected, not repaired —
  `DeterministicMetadataExtractorTest`), **amounts label-anchored** (bare
  digit runs never become money).
- **Persisted via the existing model** (`DocumentMetadata`, 34 nullable
  fields + `flags` + `raw`) into `tenant_common.document_metadata`
  (latest-wins upsert; `status` PENDING/EXTRACTED/FAILED).
- `documentType` / `documentCategory` are intentionally null at this stage —
  they belong to Classification (§11/§8 boundary).

## 5. Connectivity + events (§5)

Verified chain **Capture Job → OCR → Extracted Text → Metadata Extraction →
Metadata Persistence** with **DB records + wire payloads** (embedded broker,
real OCR): `extraction_results` row (SUCCESS/TESSERACT, pages,
confidence, combinedText) → `OCR_COMPLETED` event published **only after
persistence** and only for SUCCESS/PARTIAL (FAILED/duplicate suppressed;
Kafka soft-fail never loses the DB row) → metadata consumer re-validates
ownership (never trusts event ids; fail-closed) → `document_metadata`
EXTRACTED row with provenance (provider `hybrid-ocr`, model, pages,
confidence, source `ocr_event`) → `METADATA_EXTRACTED` pointer (status,
headline fields only).

Gates inspected/configured: `haawks.capture.ocr-completed-publish-enabled`
(`CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED`, default **false** — DB row stays
authoritative when off) and `haawks.capture.metadata-publish-enabled`
(`CAPTURE_METADATA_PUBLISH_ENABLED`, default **false**). Both were turned ON
for the real-OCR test to prove the full event chain; default-off is the
intended shipping posture (pointer events are recoverable from the DB).
The effective `OCR_COMPLETED` publisher is driven **only** by
`haawks.capture.ocr-completed-publish-enabled` (`DocumentProcessingProperties.ocrCompletedPublishEnabled`, read by `OcrCompletedPublisher`).
No incomplete or invalid metadata event is ever published: the pointer is
emitted only after a persisted EXTRACTED row, and FAILED OCR results never
produce a completion event.

**Config-hygiene finding (recorded, NOT changed):** `application.yml`
also declares a second key `haawks.ocr.ocr-completed-publish-enabled`
(`OCR_COMPLETED_PUBLISH_ENABLED`, default **true**, with a D-016 comment)
that is **unbound** — `OcrProperties` (prefix `haawks.ocr`) has no
`ocrCompletedPublishEnabled` field, so this key maps to nothing and is a
dead/legacy toggle. It is easy to mistake for the real gate (it even
defaults to `true`, the opposite of the effective key). It was left
untouched this phase (removing/wiring it is a behaviour decision, out of
scope per "implement only missing functionality"); it is listed in the
TODO for a human to decide (delete, or bind + document which is
authoritative).

## 6. Error handling & recovery (§6) — verified

- **Corrupt PDF** → CLI exit 1, FAILED, no pages → terminal `OCR_FAILED`
  (job FAILED, audit row kept).
- **Unsupported format** → magic-byte reject (`unsupported file type`) →
  FAILED/terminal.
- **Engine unavailable** → CLI FAILED or (Kotlin) absent toolchain →
  `Outcome.Unavailable` → **retryable re-queue** (`retries` bumped,
  `OCR_UNAVAILABLE`), never terminal.
- **Timeout** → per-page + whole-doc budgets; overrun → destroy + re-queue;
  cancel flag → PARTIAL with pages-done-so-far.
- **Missing language data** → FAILED (no pages), no crash.
- **Empty extraction** → blank page yields no text; metadata parks
  **PENDING** (re-drainable), not FAILED.
- **DB failure / ownership** → cross-tenant/cross-firm events refused at the
  store boundary (fail-closed, `DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`).
- **Duplicate processing** → UNIQUE (tenant,event) + `existsForEvent` →
  idempotent no-op, exactly one `OCR_COMPLETED` per occurrence.
- **Worker restart** → `CaptureJobDrainRunner` claims stale PROCESSING rows
  and re-drives to PROCESSED; a healthy in-flight row is never stolen.

## 7. Performance (§7) — measured, not claimed

Benchmark: `ocr/tools/bench.py` (4-config matrix, 100-page doc generated on
the fly) + a targeted 300-DPI / 100-DPI 100-page run
(`ocr/tools/bench100.py` → `ocr/bench-100-report.json`, the gitignored
source of truth, produced on this host 2026-12-08). Measured numbers
(`large100.pdf` = 100-page 289 MB raster document, Tesseract 5.5.0,
`OCR_WORKERS=2`; host load ≈ 11 during the run — wall times are
contended):

| Run (`bench-100-report.json`) | Status | Wall time | Per page | Avg confidence | Quality markers | Peak RSS |
|---|---|---|---|---|---|---|
| 300-DPI @ default, 100 p | SUCCESS (0 failed) | **930 s (~15.5 min)** | 9300 ms/page | 0.6343 | `L100-NNN` 5/5 | **850 MB** |
| 100-DPI, 100 p | SUCCESS (0 failed) | **161 s (~2.7 min)** | 1607 ms/page | 0.6697 | `L100-NNN` 0/5 | 850 MB (same-process lifetime max) |
| (verify pass) | scanned50.pdf (50 p, 100-DPI) | 431 s (contended) | — | — | — | — |
| invoice.pdf (1 p) | TESSERACT | 1.3–1.6 s | — | — | — | small |
| digital.pdf (10 p) | NATIVE_PDF | **12 ms** | ~1 ms | — | — | no OCR |

The 300-DPI pass spent **2757 CPU-seconds** of child time over 930 s wall ≈
2.97× on 4 cores with 2 workers — bounded parallelism, no runaway.

Two honest findings from the JSON, not papered over:

- **`peakRssMb: 850` on both rows is a `RUSAGE_CHILDREN` artifact** — the
  metric is the lifetime max across every tesseract child spawned by the
  bench process, so the 100-DPI run inherits the 300-DPI peak. 850 MB is the
  observed peak over the whole run; the bounded `OCR_WORKERS=2` page pool
  holds it flat across 100 pages (memory is not page-count-proportional).
- **Small-text quality at 100-DPI:** the verification codes were extracted
  at 300-DPI (5/5 spot-check) but **not** at 100-DPI (0/5) — the fixture's
  `L100-NNN` markers are ~11 px PIL-bitmap-font text, too small after
  100-DPI resampling. 300-DPI stays the recommended render for this
  document class; 100-DPI is a latency optimisation that trades small-text
  OCR quality on this fixture. (The `verify.py` matrix runs at the 300-DPI
  default, so its F1 numbers are unaffected.)

**The task's guard is honoured: a 100-page document is NOT claimed to
process in 5–10 s on this hardware.** Measured, a 100-page 300-DPI OCR is
**930 s (~15.5 min) contended** (about ~2.7 min at 100-DPI, where small-text
quality degrades on this fixture). The 5–10 s figure is only plausible on a
many-core / GPU-assisted profile; the benchmark matrix exists to measure
that, and no such number is asserted here. Native (text-layer) PDFs are the
fast path — 10 pages in 12 ms, no OCR at all.

## 8. Restrictions honoured (§8)

- **Classification** — untouched (only read its store in tests).
- **Client Matching** — untouched.
- **Review Queue** — untouched.
- **Automatic Filing** — not implemented.
- **Search Indexing** — not implemented.
- **core-app / identity-service** — not modified (no approval needed;
  nothing was touched).
- **No duplicated OCR pipeline** — the real-OCR test reuses the production
  `OcrClient`/CLI; fixtures are data, not logic.
- **No unfounded 100-page claim** — see §7.
- **No shared-resource mutation** — no shared-DB writes, no shared-state
  flips; live-broker replay parked as a TODO.

## 9. Deliverables

- `PHASE_3_IMPLEMENTATION_REPORT.md` (this file)
- `PHASE_3_TEST_CASES.md`
- `PHASE_3_TEST_EXECUTION_REPORT.md`
- `PHASE_3_OCR_ACCURACY_REPORT.md`
- `PHASE_3_TODO.md`

## 10. Completion-criteria traceability (§10)

| Criterion | Evidence |
|---|---|
| OCR actually executes | Real Tesseract 5.5.0 ran over 13 real documents; `RealOcrPipelineTest` PASSED with the production `OcrClient` (no stub). |
| Actual document text extracted | `extraction_results.combinedText` = real OCR output (`12342.50`, `ACME LEGAL LIMITED`, `SCAN50-…` codes) — see accuracy report + execution report §3. |
| Metadata extracted & validated | `document_metadata` EXTRACTED row from the real text; every §4 field present where in the source, null where absent (no invention); date/amount validation in `DeterministicMetadataExtractorTest`. |
| Results persisted | `extraction_results` + `document_metadata` rows asserted in-suite; provenance JSONB captured. |
| Required events published | `OCR_COMPLETED` (post-persist, SUCCESS/PARTIAL only) + `METADATA_EXTRACTED` pointer read back off the embedded broker. |
| Error & retry verified | §6 matrix executed (corrupt/unsupported/engine-missing/timeout/language-missing/empty/duplicate/restart). |
| Actual test evidence | Kotlin suite 249/0/0 (3 designed skips); real-OCR test PASS; verify.py accuracy matrix; bench reports. |
