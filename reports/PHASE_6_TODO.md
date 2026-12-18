# PHASE 6 — Staff Correction & Document Approval · TODO / Open Items

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

## Done
- [x] 12-field metadata correction panel (versioned, original-preserving) wired to `/documents/{id}/corrections`.
- [x] Classification correction (type/category) wired to `/decision` (CORRECTED).
- [x] Client assignment panel — firm-client search + assign/reassign existing client only (no creation).
- [x] Approve / Reject wired to `/approve` + `/decision`; idempotent approve.
- [x] Correction-history + sealed audit-trail panel.
- [x] Read-only (403) gating on write actions; backend gate-then-withContext invariant.
- [x] Frontend: 16/16 `ReviewQueue.test.tsx`, 87/87 full vitest, `tsc` clean.
- [x] Backend: CorrectionServiceTest 12/12, ReviewQueueServiceTest 20/20.

## Not executed here (carried to Phase 8 connectivity report)
- [ ] Read-only live leg: assert these `/api/v1/staff` endpoints against the shared Postgres with
      real staff JWTs (no data mutation). Consistent with the Phase 5 posture — not run while a
      live Kafka batch is in flight.

## Deferred / out of scope for Phase 6 (per brief §11)
- [ ] Automatic filing + final document placement → **Phase 7** (FilingStatusPanel here is a
      read + authorized-retry trigger only).
- [ ] Search indexing — out of scope for all of Week 4.
- [ ] Any core-app / identity-service change — requires explicit approval (none done).
- [ ] V28 document-lifecycle status changes — forbidden; filing uses its own `document_filing.status`.

## Known minor (non-blocking)
- The correction panel echoes extracted originals (e.g. `2025/26`, `1250.00`), so a couple of
  detail-screen assertions use `getAllByText` counts instead of a singlet. Cosmetic test-authoring
  choice only; no production impact.
