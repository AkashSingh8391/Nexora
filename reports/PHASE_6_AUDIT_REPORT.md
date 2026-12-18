# PHASE 6 — Staff Correction & Document Approval · Audit Report

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

Purpose: confirm the correction + approval surface is **original-preserving, versioned,
tenant-scoped, and fail-closed**, and that no forbidden change was made.

## 1. Correction model is versioned and original-preserving

- `CorrectionService.correctMetadata` is **append-only**: a new row per correction
  (`version` increments; `originalValue` captured at write time and never mutated).
- The effective value downstream reads (`effectiveValue`) is the newest correction, else the
  extractor value — the original is always retrievable, never overwritten.
- `KNOWN_METADATA_FIELDS` validates the field vocabulary; an invented / out-of-vocabulary
  field → 400. Blank values are rejected (the UI cannot "correct" a field to nothing it
  wasn't).

## 2. Identity + timestamps are recorded

- Each correction row records `correctedBy` (the acting staff user, from the verified JWT)
  and `correctedAt` (seal time).
- Decisions (approve / reject / correct) are hash-chained `ReviewAuditRecorder` events with
  `actorUserId`, `occurredAt`, `chainSeq`, `eventHash` — tamper-evident.

## 3. Client assignment is existing-only and tenant-validated

- `ClientAssignmentPanel` offers only firm client ids from `clientsApi.list` (core-app,
  tenant-scoped) + the pipeline's alternatives. **No client-creation path exists in the UI.**
- The backend re-validates the assigned client belongs to the acting firm on `/decision`;
  cross-firm ids are rejected (fail-closed).
- An unresolved client (no assignment, no confirmed suggestion) cannot be approved for
  filing — the filing stage returns `EXCEPTION`, it does not guess.

## 4. Approval idempotency + separation from document lifecycle

- `approve` is idempotent (re-approve → no-op, filing hand-off re-runs only, no duplicate
  audit event).
- Decisions are FINAL; re-deciding → 409.
- Review-queue statuses (PENDING/IN_REVIEW/APPROVED/CORRECTED/REJECTED) are a distinct enum
  from the V28 document-lifecycle statuses on `files.status`. **No V28 status was changed.**
- Rejected documents never enter automatic filing.

## 5. Authorization is backend-gated, JWT-bound

- Every correction / decision / approval endpoint runs a standalone capability gate
  (WRITE: `client_file:write` / `clients:write`) **before** the scoped store read
  (gate-then-`withContext` invariant). A read-only reviewer gets 403, not a silent no-op.
- The acting tenant/firm is bound from the verified HMAC JWT (`JwtContextFilter`); the
  frontend never sends or guesses a tenant/firm id. RLS is the independent second layer.

## 6. Boundary confirmation

| Constraint | Status |
|---|---|
| core-app / identity-service unmodified without approval | ✅ not modified |
| V28 document-lifecycle statuses unchanged | ✅ unchanged (filing uses its own `document_filing.status`) |
| No Review Queue / OCR / extraction / classification reimplementation | ✅ reused |
| Automatic filing left to Phase 7 | ✅ (FilingStatusPanel is a read + authorized-retry trigger only) |
| No Search Indexing | ✅ none |
| No invented metadata values | ✅ blank/unknown rejected, original preserved |

**Finding:** No defects. The correction/approval surface meets every Phase-6 §1–§9
restriction and is fail-closed and tenant-isolated.
