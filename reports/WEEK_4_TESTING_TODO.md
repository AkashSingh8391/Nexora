# WEEK 4 — Testing TODO / Open Items

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

## Not executed this session (deliberate, not failures)

- [ ] **Live connectivity leg** (`WEEK_4_CONNECTIVITY_REPORT.md` runbook, sections A–F):
      shared-Postgres read, Wasabi HEAD/GET, Kafka topic/DLQ inspection, E2E scenarios
      A–F with **nonce** re-drives. Held back consistent with the Phase 5 posture (no live
      Kafka batch in flight; 5 live PENDING rows must stay PENDING). No live result is
      claimed as a pass.
- [ ] **Real-OCR run**: `RealOcrPipelineTest` self-skipped (no `OCR_PYTHON`/`OCR_TESSERACT`
      in this run). To actually exercise it: `OCR_PYTHON=~/.tools/ocr-venv/bin/python
      OCR_TESSERACT=$HOME/.tools/tesseract/run-tesseract ./gradlew
      :services:capture-service:test --tests "com.haawks.capture.RealOcrPipelineTest"`.
- [ ] **Wasabi live**: `WasabiStorageIntegrationTest` self-skipped (no creds). Needs the
      live bucket creds to run.

## Open defects to close (from `WEEK_4_DEFECT_REGISTER.md`)

- [ ] **BUG-2** — unknown `clientFileId` on upload returns 500; expected 404.
- [ ] **BUG-3** — login is email-case-sensitive (identity-service; needs approval to change).
- [ ] **RLS-HYGIENE** — app runs as the `postgres` superuser (`BYPASSRLS`); RLS inert at
      runtime. Recommended: least-priv runtime role + firm-scoped `files_tenant_policy`.
- [ ] **TEST-DEBT** — `ClientFileIntegrationTest."staff without a client file grant is
      denied"` assertion is stale (fails on original code too).

## Constraints observed (no work to do — guardrails, not tasks)

- [x] No production data deleted; no secrets printed.
- [x] No identity-service change without approval (BUG-3 left open, not "fixed" by hand).
- [x] No core-app change without approval (BUG-1 was previously approved+fixed; BUG-2 left
      open, not patched in this QA pass).
- [x] No Search Indexing; no V28 lifecycle-status change.
- [x] No mock/fake results: the 5 backend skips are counted as skips, and the live legs are
      reported as not-executed, not passed.

## Ready to run when the environment allows

- [ ] Execute the connectivity runbook on the shared Postgres + a Kafka broker + the Wasabi
      bucket (nonce-driven E2E A–F), then flip the `[LIVE]` boxes and record actual
      outcomes — that converts the current verdict to an executed-verification.
