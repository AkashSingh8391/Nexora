# PHASE 6 — Staff Correction & Document Approval · Implementation Report

**Branch:** `Sprint_4` · **Scope:** staff metadata + classification correction, client
assignment, document approval, audit history, and the frontend wiring that surfaces all
of it on the review-queue detail screen.
**Date:** 2026-12-09.

---

## 0. Reuse vs. new work (brief §1, §11)

Phase 6 is deliberately **thin on the backend** because the Week-4 correction + approval
machinery already exists and is database-backed. This phase reuses it, not reimplements it:

| Brief section | Existing backend (reused, unchanged or minimally extended) | New in this phase |
|---|---|---|
| §2 Metadata correction | `CorrectionService` + `CorrectionStore` (versioned, append-only, original-preserving, `KNOWN_METADATA_FIELDS` vocabulary validation, audit-sealed) on `POST/GET /documents/{id}/corrections` | 12-field correction editor on the detail screen |
| §3 Classification correction | `ReviewQueueService.decide` (CORRECTED decision: client/type/category) on `POST /review-queue/{id}/decision` | classification correction picker + save |
| §4 Client assignment | `decide(CORRECTED, assignedClientId)` + firm client list `GET /review-queue/clients` + core-app `clientsApi.list` | firm-client search/assign panel (no client creation) |
| §5 Approval | idempotent `approve` + final-decision guard on `POST /review-queue/{id}/approve` / `/decision` | approve/reject UI + confirm |
| §7 Audit history | `ReviewAuditRecorder` sealed chain + `GET /review-queue/{id}/history` + correction rows | correction-history panel (previous→new, staff, when, reason) |

No core-app or identity-service code was changed. No V28 document-lifecycle status was
changed. Review-queue statuses (PENDING/IN_REVIEW/APPROVED/CORRECTED/REJECTED) are kept
strictly separate from document-lifecycle statuses, as required.

### Backend files touched (minimal, in `services/capture-service`)

- `correction/CorrectionService.kt` — versioned `correctMetadata`, `history`, `effectiveValue`;
  seals `document_review.metadata_corrected` audit events; `KNOWN_METADATA_FIELDS` rejects
  invented fields (400).
- `web/ReviewStaffController.kt` — exposes the correction / decision / approve /
  filing-location / file endpoints on `/api/v1/staff`.
- `web/ReviewApiExceptionHandler.kt` — maps domain exceptions to a stable HTTP table
  (400 invalid field, 403 no capability, 404 unknown doc, 409 final/re-decide, 413 preview).
- `review/ReviewAuditRecorder.kt` — sealed, hash-chained audit trail (action, actor,
  resource, details, timestamp, chainSeq, eventHash).

### Frontend files (new / modified, in `clients/web`)

- `lib/api/review.ts` — added the Phase-6 API surface + types:
  `CorrectionPayload`, `CorrectionRecord`, `FilingMethod`, `FilingLocation`,
  `CORRECTABLE_METADATA_FIELDS`, and `reviewApi.correct / corrections / filingLocation /
  fileDocument`.
- `features/workspace/ReviewCorrection.tsx` — the four panels:
  `MetadataCorrectionPanel`, `CorrectionsHistoryPanel`, `ClientAssignmentPanel`,
  `FilingStatusPanel` (+ `useFirmClients` firm-client search hook).
- `features/workspace/ReviewQueue.tsx` — mounts the panels into the detail screen's
  left/right columns; read/write capability gating from the JWT-bound role.
- `features/workspace/review-queue.css` — Phase-6 styles (correction grid, history rows,
  client-assign, filing status) + 900 px responsive collapse.

---

## 1. §2 Metadata correction — the 12 correctable fields

`MetadataCorrectionPanel` renders the 12 staff-editable groups from
`CORRECTABLE_METADATA_FIELDS` (`clientName`, `companyRegistrationNumber`,
`clientReferenceNumber`, `documentTitle`, `documentDate`, `taxReference`, `financialYear`,
`taxPeriod`, `totalAmount`, `currency`, `businessAddress`, `postcodes`).

Each field:
- shows the **extracted original read-only** (never overwritten — the value on the
  correction row is `originalValue` + `correctedValue`);
- has an editable "corrected" input prefilled from the original;
- saves a **versioned** correction via `reviewApi.correct` → a new row, `correctedBy` =
  the acting staff user, `correctedAt` = the seal time, optional sealed `reason`;
- an unchanged value is a backend no-op (returns the latest row, no duplicate version);
- **blank / invented / out-of-vocabulary values are rejected by the backend** (400) — the
  UI never invents a value the extractor didn't produce.

The original value is preserved on every row; the effective (latest) correction is what
downstream filing reads (`CorrectionService.effectiveValue`), so a correction always wins
over the extracted value.

## 2. §3 Classification correction

The detail screen's "Correct classification" block edits the document type and/or category
and saves a **CORRECTED** decision via `reviewApi.decide({ decision: 'CORRECTED',
assignedDocumentType?, assignedCategory? })`. The original classification is preserved and
the change is sealed into the audit trail. A CORRECTED decision requires at least one
correction field (client, type, or category) — the backend 400s otherwise.

## 3. §4 Client assignment

`ClientAssignmentPanel`:
- searches **existing firm clients** through `clientsApi.list({ search, size:50,
  status:'ACTIVE' })` (core-app, tenant-scoped — the backend validates ownership);
- shows the pipeline's **suggested** client and the AMBIGUOUS **alternatives**;
- assigns / reassigns only an **existing** client id from that set (never creates one);
- the assignment is a **CORRECTED** decision (`assignedClientId`) sealed via `/decision`.

The backend re-validates the client belongs to the acting firm on every assignment —
cross-firm ids are rejected.

## 4. §5 Document approval

- **Approve** (`reviewApi.approve`) is idempotent: re-sending on an already-APPROVED row is
  a safe no-op that re-runs the filing hand-off only.
- **Reject** records a REJECTED decision with a mandatory reason; a rejected document never
  enters automatic filing.
- A **CORRECTED** document with no resolved client cannot be approved for filing (the
  filing stage fails closed on an unresolved client).
- Review statuses stay separate from document-lifecycle statuses; decisions are FINAL
  (re-decide → 409).

## 5. §6 Frontend wiring

All correction + approval actions are wired to the real `/api/v1/staff` facade:
editable metadata, editable classification, the client selector, save/approve confirmation,
the rejection dialog, inline validation-error display, and the correction-history +
reviewer panels. Write actions are gated on the JWT-bound role's capability (403 for a
read-only reviewer); the frontend never sends or guesses a tenant/firm id.

## 6. §7 Audit history

`CorrectionsHistoryPanel` lists the sealed correction trail: **field, previous value → new
value, staff, timestamp, action, reason**, newest first. Decisions (approve / reject /
correct) are hash-chained `ReviewAuditRecorder` events with actor + chainSeq.

---

## 7. Tests

Frontend: `ReviewQueue.test.tsx` extended with Phase-6 cases (metadata edit, invalid
metadata 400, client reassignment via the assign panel, filing status/destination + retry,
and the empty 404 filing state). All 87 vitest tests in `clients/web` pass; `tsc --noEmit`
clean. Backend correction + review suites (CorrectionServiceTest 12, ReviewQueueServiceTest
20) are green. See `PHASE_6_TEST_CASES.md` / `PHASE_6_TEST_EXECUTION_REPORT.md`.

## 8. Out of scope (per brief §11)

Automatic filing + final placement → **Phase 7**. Search indexing → not in scope. No
Review Queue / OCR / metadata-extraction / classification reimplementation. No
core-app / identity-service changes without approval. No V28 lifecycle-status changes.
