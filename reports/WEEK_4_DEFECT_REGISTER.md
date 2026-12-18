# WEEK 4 — Defect Register

**Date:** 2026-12-09 · **Branch:** `Sprint_4` · **Author:** independent QA pass (Phase 8).

Scope rule: only defects with **evidence** are recorded (a failing test, a live reproduction,
or a code-level finding). No speculative defects, no mock-as-proof items.

## Open defects (carried from earlier Week-4 audits; not introduced by Phases 5–7)

| ID | Sev | Module | Defect | Evidence | Status |
|---|---|---|---|---|---|
| BUG-2 | Low | core-app · client-file upload | Upload with an **unknown** `clientFileId` returns **500** instead of 404 | Week-4 upload audit (`Docs/Week 4 Upload Audit/UPLOAD_FUNCTIONALITY_AUDIT.md` §7/§11) | Open — follow-up |
| BUG-3 | Low | identity-service · login | Login is **email-case-sensitive** (a differing-case email is treated as unknown user) | Week-4 upload audit | Open — follow-up (needs identity-service approval to change) |
| RLS-HYGIENE | Med | runtime DB access | The running app connects as the `postgres` superuser (`BYPASSRLS`), so RLS policies are **inert at runtime**; `files_tenant_policy` (V9) checks tenant but not firm | Week-4 upload audit "amplifier" note | Open — least-priv runtime role + firm-scoped policy are the recommended fix |

## Resolved this week (recorded for traceability)

| ID | Sev | Module | Defect | Resolution | Evidence |
|---|---|---|---|---|---|
| BUG-1 | Critical | core-app · client-file upload/create | Cross-tenant write: Firm B's `FIRM_ADMIN` could create files on / upload into Firm A's client file | `upload` now re-validates via `resolveClientFile` after `requireFileAccess`; `create` gained a tenant+firm client existence check; 6 regression tests | Live-verified 2026-12-07 (cross-firm upload → 403, create → 404, same-firm → 201) |
| TEST-DEBT | Low | core-app · client-file test | `ClientFileIntegrationTest."staff without a client file grant is denied"` fails on original code too (stale "No client-file grant" message assertion) | Pre-existing test debt; assertion not updated | Fails independently of the BUG-1 fix |

## Known operational risk (not a code defect — recorded so it is never "rediscovered" mid-test)

| ID | Kind | Module | Risk | Mitigation |
|---|---|---|---|---|
| OPS-1 | Kafka | capture consumer group | A **second consumer** joining the `capture-service` group (an OCR-off instance, or a stray `@SpringBootTest`) steals messages and stalls "PROCESSED, no extraction row" in live E2E | Re-drive with **nonce bytes** (a new object), never an identical re-upload; run no `@SpringBootTest` suite while a live batch is in flight |
| OPS-2 | Toolchain | OCR | Running `ocr/tools/` scripts directly without `TESSERACT_BIN` silently lands every run FAILED (the binary is resolved via env/PATH by the Python engine) | `TESSERACT_BIN=$HOME/.tools/tesseract/run-tesseract` for direct script runs; `OCR_PYTHON`+`OCR_TESSERACT` for the gradle test |

## No new defects found in Phases 5–7

The Phase 5 review-queue, Phase 6 correction/approval, and Phase 7 filing work introduced
**no new defects**: all their suites pass (capture-service 274/0, core-app 327/0,
identity-service 20/0; the 5 skips are env self-skips — Wasabi creds, OCR toolchain,
smoke-PG — see `WEEK_4_TEST_EXECUTION_REPORT.md`).

**Readiness input:** the open items (BUG-2, BUG-3, RLS-HYGIENE, TEST-DEBT) are all
pre-existing and low/medium severity; none blocks the capture pipeline or the filing path.
This feeds the final verdict in `WEEK_4_TEST_EXECUTION_REPORT.md` → **READY WITH ISSUES**.
