# Phase 3 — OCR & Metadata Extraction · TODO / Follow-ups

**Date:** 2026-12-08

## Done in this task

- [x] Audited the full OCR + metadata pipeline (§1) — confirmed it is
      complete but **dormant** on this host (no Tesseract, no venv).
- [x] Provisioned the OCR runtime (§2) under the gitignored
      `~/.tools/` convention: Tesseract **5.5.0** (user-space, wrapper
      `~/.tools/tesseract/run-tesseract` + `LD_LIBRARY_PATH` +
      `--tessdata-dir eng`) and a durable Python venv `~/.tools/ocr-venv`
      (PyMuPDF/OpenCV/Pillow/python-docx/openpyxl). Verified `OCR_ENABLED`
      + `OCR_PYTHON` + `OCR_TESSERACT` enable the real path.
- [x] Real OCR executed over the §3 document matrix (`verify.py`): digital /
      scanned / low-quality / mixed / JPG / PNG / multi-page / blank /
      invoice / docx / xlsx / corrupt — **12 of 13 files pass their verify
      gate** (incl. the negative gates: corrupt-must-reject, blank-expected);
      of the 11 text-quality cases, **10 pass** the 0.8 gate; the sole
      failure is the out-of-scope 90° rotation (recorded, not papered).
- [x] Generated the two missing §3/§4 fixtures and wired them into
      `make_fixtures.py`: `rotated90.jpg` (rotated-image case) +
      `meta_scanned.pdf` (a no-text-layer page carrying every §4 metadata
      label — the real-OCR test's ground truth).
- [x] Metadata extraction (§4) verified end-to-end on **real** Tesseract
      text: every labelled field extracted, missing fields null (no
      invention), original values preserved, dates/amounts validated,
      persisted to `tenant_common.document_metadata` (existing model).
- [x] Connectivity + events (§5): `Capture Job → OCR → Text → Metadata →
      Persist` proven with DB rows + wire payloads on an embedded broker;
      `OCR_COMPLETED` (post-persist, SUCCESS/PARTIAL only) and
      `METADATA_EXTRACTED` pointer both published and read back; both
      publish gates inspected + configured (default-off posture confirmed).
- [x] Error handling (§6) exercised against the real CLI + in-suite:
      corrupt, unsupported, engine-missing, timeout/cancel, missing
      language data, empty extraction, duplicate, worker-restart/drain.
- [x] Performance (§7) measured — final `bench-100-report.json` (300-DPI:
      930 s / 100 p contended; 100-DPI: 161 s, small-text markers drop out)
      folded into the implementation report §7. **No 5–10 s claim made.**
- [x] Real-OCR pipeline test `RealOcrPipelineTest` (production `OcrClient`,
      toolchain-guarded skip) — PASSES with the toolchain, skips cleanly
      without it.
- [x] Full Kotlin suite: 249 tests, 0 failures, 0 errors (3 designed
      opt-in skips).
- [x] All five Phase 3 reports written with real execution evidence.

## Explicitly deferred / out of scope (per §8 restrictions)

- [ ] Classification / Client Matching / Review Queue changes — **not
      touched** (boundary: `documentType`/`documentCategory` stay null at
      the metadata stage; they are the Classification stage's job).
- [ ] Automatic Filing — not implemented.
- [ ] Search Indexing — not implemented.
- [ ] core-app / identity-service — **not modified**.

## Config-hygiene findings (decide, not auto-fixed)

- [ ] **Dead/unbound toggle `nexora.ocr.ocr-completed-publish-enabled`**
      (`application.yml` line ~182, `OCR_COMPLETED_PUBLISH_ENABLED`,
      default `true`). `OcrProperties` (prefix `nexora.ocr`) has NO
      `ocrCompletedPublishEnabled` field, so this key binds to nothing;
      the REAL `OCR_COMPLETED` publisher gate is
      `nexora.capture.ocr-completed-publish-enabled`
      (`CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED`, default **false**).
      Decide: delete the dead key (recommended — it defaults to `true`,
      the opposite of the effective gate, and invites confusion) or bind
      it + document which is authoritative.
- [ ] **`OcrProperties.enabled` vs pipeline enablement:** `OCR_ENABLED`
      (`nexora.ocr.enabled`, default false) is the single master switch
      for the OCR step (`OcrExtractionStep.Skipped` when off). Fine as
      documented; just confirm the runbook/CI matrix always sets it
      together with `OCR_PYTHON` / `OCR_TESSERACT` so the toolchain
      never enables without an interpreter.

## Follow-ups worth scheduling

- [ ] **Full 4-config `bench.py` matrix on an idle host.** The targeted
      100-page run (`ocr/tools/bench100.py` → `bench-100-report.json`) covers
      the production config at 300/100 DPI (final numbers: 930 s / 161 s
      contended — the 4-config matrix on an **idle** host will differ and is
      the clean comparison artifact). Each config does a full pass over the
      small fixtures + the on-the-fly 290 MB large100, so it is ~30–40 min at
      300 DPI on 4 cores. Until PaddleOCR is installed, configs 2–4 report
      their honest degradation note, not a fake MyOCR column.
- [ ] **Live P1 Kafka broker (`:9094`) replay of the OCR chain.** The dev
      broker was down this session, so connectivity was proven on the
      embedded in-JVM broker + the broker-less drain-runner path. When the
      broker is up, replay one real `OCR_COMPLETED` / `METADATA_EXTRACTED`
      and confirm the downstream consumers off the wire.
- [ ] **Opt-in native-Postgres smoke tests** (`SMOKE_PG_URL/USER/PASS`):
      `PostgresTypeBindSmokeTest` + `DrainClaimFunctionSmokeTest` are
      JUnit-assumption-skipped in a plain run. Run them against the shared
      DB **only with explicit approval** (they touch the shared-resource
      guard — do not force in CI).
- [ ] **PaddleOCR "MyOCR" second engine** (data-residency gate §6).
      Currently OFF / not installed. To enable: install PaddleOCR into the
      venv + set `OCR_FALLBACK=1` / `OCR_PRIMARY`/backend per `engine.py`,
      and for a *remote-API* MyOCR, register an adapter **after** the
      residency review. Do not invent a remote endpoint.
- [ ] **90°-rotated-image auto-rotation.** Out of the current
      single-language (`eng`, no auto-rotate) config; surfaced today as a
      quality-gate FAIL (garble at conf 0.23). If rotated scans are a real
      input, add a rotation pass (e.g. PIL `ImageOps.exif_transpose` +
      deskew) before Tesseract and re-baseline the fixture.
- [ ] **Extra language traineddata** (`OCR_LANGS` beyond `eng`). Missing
      language data currently → clean FAILED (D5). Add `hin`/other
      traineddata to the prefix when needed; the Dockerfile pins `eng`
      only today.
- [ ] **Durable venv note:** `~/.tools/ocr-venv` is a copy of the working
      `/tmp/nexora-ocr-venv`. The Docker image is the canonical runtime
      (pinned toolchain); on a fresh dev host, re-provision via
      `ocr/requirements.txt` + the Tesseract pin in `ocr/Dockerfile`
      (or the `.tools/` convention).
- [ ] **OCRmyPDF searchable PDF/A artifact** (parked T8-03 upstream) —
      Ghostscript is pinned in the Dockerfile but unused by the
      extract-only pipeline; the artifact step is a separate task.
- [ ] **Large-document tuning knob:** the `OCR_DOCUMENT_TIMEOUT_S` (1800 s)
      and `OCR_WORKERS` (2) are the levers for very large / slow scans;
      document the recommended values per hardware profile in runbook form.

## Not modified (per §8)

- Classification, Client Matching, Review Queue, Automatic Filing, Search
  Indexing — untouched.
- core-app, identity-service — untouched.
- No existing OCR pipeline duplicated; the new test reuses the production
  `OcrClient`/CLI.
- No shared-DB writes and no shared-state mutations during testing.

## Test-artifact notes (optional cleanup)

- `RealOcrPipelineTest` writes rows under the shared H2 `test` profile DB
  (in-memory, wiped per run) — **nothing persists to the shared team
  Postgres**, so there is no shared-DB cleanup owed.
- The `extraction_results` / `document_metadata` rows from the real-OCR run
  live only in the H2 test DB and are torn down with it.
