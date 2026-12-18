# PHASE 7 — Automatic Filing & Final Document Placement · TODO / Open Items

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

## Done
- [x] Verified the full filing engine against brief §2–§9 (trigger, placement, folder
      templating/reuse, provenance, Wasabi-untouched, idempotency, fail-closed, security).
- [x] `FilingServiceIntegrationTest` 17/17 + `ReviewQueueFilingIntegrationTest` 7/7 on a
      real H2 `tenant_common` schema.
- [x] UI seam: `FilingStatusPanel` (status / final folder / FY / filed-at / failure reason /
      retry) wired to `/documents/{id}/filing-location` + `/documents/{id}/file`; 3 frontend
      filing cases green; `tsc` clean.
- [x] Auto-file switch `CAPTURE_FILING_AUTO_FILE_ENABLED` (default `false`) + FY folder
      format confirmed in `application.yml` / `FilingProperties`.

## Not executed here (carried to Phase 8 connectivity report)
- [ ] Live Wasabi PUT/GET-after-file + a forced storage-failure retry, against the real
      bucket (read-only verification; no data deletion). Recorded, not faked.
- [ ] Read-only live leg: assert a PENDING filing intent + a staff-assisted trigger against
      the shared Postgres with real staff JWTs (only if no live Kafka batch is in flight —
      consumer-group trap).

## Deferred / out of scope (per brief §11)
- [ ] Search indexing — out of scope for all of Week 4.
- [ ] Any change to the client-file / review-queue / OCR / metadata / classification
      components — none made (reused only).
- [ ] V28 document-lifecycle status changes — forbidden; filing uses its own
      `document_filing.status`.
- [ ] core-app / identity-service modifications — none done, none required.
