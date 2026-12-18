# PHASE 5 — Review Queue API Report

**Branch:** `Sprint_4` · **Date:** 2026-12-10 · **Service:** capture-service (`:8085`)
**Facade base:** `/api/v1/staff` · **Auth:** identity-issued HMAC Bearer JWT only — the acting tenant/firm/user are bound by `JwtContextFilter` from the verified token claims (`jwt.tenant` / `jwt.firm` / `jwt.user` / `jwt.role` request attributes). **No `X-Tenant` / `X-Firm` header is ever read.** Every response below is scoped to the token's own tenant+firm; RLS and the capability gates (`ReviewAuthorization`: read = `client_file:read|client_file:preview|client_file:download`, write = `client_file:write|clients:write`, plus the `*` wildcard) run on every call.

Phase 5 adds the **read surface** of the review queue (the paged/filterable worklist, the six per-document detail reads and the firm's client-name map) and the frontend that consumes it. The decision surface (`/claim`, `/decision`, `/approve`, corrections, filing) already existed from the Week-4 review/correction/filing services; Phase 5 reuses it unchanged and wires the UI's Open / Reject / Save-changes / Confirm actions to it.

---

## 1. The new endpoints (Phase 5)

### 1.1 `GET /api/v1/staff/review-queue` — paged, filterable worklist

The list the review screen renders. All parameters optional; all filters are ANDed inside the acting tenant+firm. `status` is repeatable (`status=A&status=B` — Spring's `Set<ReviewStatus>` binding); when omitted the worklist defaults to the OPEN set `{PENDING, IN_REVIEW}`.

| Param | Type | Default | Semantics |
|---|---|---|---|
| `status` | `ReviewStatus` (repeatable) | `{PENDING, IN_REVIEW}` | `IN` on `status`; any of `PENDING / IN_REVIEW / APPROVED / CORRECTED / REJECTED` |
| `search` | string | — | `ILIKE %s%` on `original_filename` OR `document_type` |
| `docType` | string | — | exact `document_type` |
| `category` | string | — | exact `category` |
| `client` | client id | — | `suggested_client_id = c OR assigned_client_id = c` — **the id, never a name**; the backend resolves it within the firm |
| `reason` | string | — | `ILIKE %r%` on `review_reason` (the pipeline's gate tags, e.g. `LOW_MATCHING_CONFIDENCE`) — added in Phase 5 |
| `minConfidence` | 0.0–1.0 double | — | hits **either** confidence scale: `COALESCE(classification_confidence,0) >= m OR COALESCE(client_matching_confidence,0) >= m` |
| `from`, `to` | ISO-8601 instants | — | `enqueued_at` range, inclusive |
| `page` | int, 0-based | `0` | clamped 0..9999 |
| `size` | int | `20` | clamped 1..200 |

**Response 200** — `total` counts the **filtered** set (the UI paginates against the filtered worklist, not the whole firm), and `clientNames` is the firm's live id→name map so row client labels are server-resolved (§7 "never trust frontend ids"):

```jsonc
{
  "items": [
    {
      "id": "…", "documentId": "…", "originalFilename": "q1_bank_statement.pdf",
      "documentType": "BANK_STATEMENT", "category": "SOURCE_FINANCIAL_RECORDS",
      "metadata": "{…}",                       // raw JSON snapshot string
      "classificationConfidence": 0.99,        // the two confidences stay SEPARATE
      "clientMatchingConfidence": 0.70,
      "suggestedClientId": "…", "suggestedClientName": "Alpha Traders",   // names embedded for this firm
      "reviewReason": "LOW_MATCHING_CONFIDENCE: …",
      "status": "PENDING",
      "assignedClientId": null, "assignedClientName": null,
      "assignedDocumentType": null, "assignedCategory": null,
      "reviewerUserId": null, "reviewNotes": null,
      "enqueuedAt": "…", "reviewedAt": null, "updatedAt": "…"
    }
  ],
  "clientNames": { "…client-id…": "Alpha Traders" },
  "total": 5, "page": 0, "size": 20
}
```

**Errors:** 401 `UNAUTHENTICATED` (no/invalid token — the JWT context guards), 403 `UNAUTHORIZED_REVIEWER` (capability denied; the denial is sealed into the audit chain first), 400 `BAD_REQUEST` (unparseable `status`/`from`/`to`).

Ordering is `enqueued_at ASC, id ASC` — oldest first, deterministic page boundaries.

### 1.2 `GET /api/v1/staff/review-queue/clients` — the firm's live client names

```jsonc
{ "…client-id-a…": "Alpha Traders", "…client-id-b…": "Beta Holdings" }
```

The source for the UI's **Client filter dropdown** (options are ids; the filter sends the id to `/review-queue?client=…`) and for any row label the embedded map doesn't already cover. One firm-scoped read (`ClientRecordRepositoryJdbc.clientsForFirm`, RLS-scoped like every other client read). A token of another firm gets that firm's (empty) map or a 403 — never this firm's clients. Read-capability gated; no new authorisation.

### 1.3 `GET /api/v1/staff/review-queue/{documentId}` — detail + §6 confidence snapshot

```jsonc
{
  "item": { /* the queue row, same shape as 1.1 items */ },
  "confidenceRecord": {
    "documentId": "…",
    "classificationConfidence": 0.82,
    "clientMatchingConfidence": 0.64,
    "overallDecision": "REVIEW_REQUIRED",      // AUTO_PROCESS | REVIEW_REQUIRED | UNMATCHED | AMBIGUOUS | PROCESSING_FAILED
    "reasons": ["LOW_MATCHING_CONFIDENCE"],    // the persisted gate tags
    "reviewStatus": "PENDING",
    "suggestedClientId": "…", "assignedClientId": null
  } | null
}
```

`confidenceRecord` is `null` when the confidence snapshot was never persisted (e.g. a hand-enqueued row); the `item` is always present (the item exists or it's a 404). Both the two confidences and the gate **reasons** surface — the screen keeps them separate and never blends them.

**Errors:** 401 / 403 / 404 `NOT_FOUND` (no queue item for this document in this firm) / 400.

### 1.4 `GET …/{documentId}/document` — original-document info

```jsonc
{
  "documentId": "…", "originalName": "report.pdf", "mimeType": "application/pdf",
  "sizeBytes": 1024, "uploadedAt": "…",
  "clientFileId": null,            // null ⇒ general-inbox document
  "inGeneralInbox": true,          // derived: file row exists AND client_file_id is NULL
  "suggestedClientId": "…", "suggestedClientName": "Alpha Traders",
  "assignedClientId": null, "assignedClientName": null
}
```

The `files` row's preview-relevant fields; a missing file row (document deleted from storage scope) is a UI state, not an error — the queue row remains the authoritative snapshot. The per-document item gate applies: **a document with no queue row in this firm is a 404 on all six detail reads**, including this one (consistent semantics; a stray `files` row alone is not addressable).

### 1.5 `GET …/{documentId}/ocr-text` — latest OCR extraction

```jsonc
{
  "documentId": "…", "status": "SUCCESS",     // PENDING when no extraction row yet
  "fileType": "PDF", "totalPages": 1, "failedPages": null, "fallbackPages": null,
  "avgConfidence": 0.97,
  "combinedText": "page one text\npage two text",
  "pagesJson": "[{\"page\":1,…}]",            // raw JSON string, per-page breakdown
  "methodCounts": "{\"NATIVE_PDF\":1}",       // raw JSON string, {method: count}
  "lastError": null
}
```

Reads the latest `extraction_results` row only — **no OCR is re-run** (Phase 5 is read-only over the pipeline; §9: OCR is not modified).

### 1.6 `GET …/{documentId}/metadata` — extracted metadata + provenance

```jsonc
{
  "documentId": "…", "status": "EXTRACTED",   // PENDING when no row yet
  "errors": null,
  "metadata": { "clientName": "Beta Holdings", "vatNumber": "GB123456789", "totalAmount": "1250.00" },
  "provenance": { "provider": "native-pdf", "pages": 1, "confidence": 0.97 },
  "extractedAt": "…"
}
```

### 1.7 `GET …/{documentId}/classification` — result + alternatives

The persisted Phase-4 `ClassificationRecord`, parsed read-only (nothing re-classified):

```jsonc
{
  "documentId": "…", "documentType": "TAX_COMPUTATION", "category": "COMPLIANCE_OUTPUTS",
  "classificationStatus": "CLASSIFIED", "classificationConfidence": 1.0,
  "matchingStatus": "AMBIGUOUS", "matchedClientId": null, "matchingConfidence": 0.0,
  "documentExcerpt": null, "errors": null, "processedAt": "…",
  "classification": { "documentType": "…", "category": "…", "status": "CLASSIFIED", "confidence": 1.0, "reasons": ["signal hit"] },
  "clientMatching": {
    "status": "AMBIGUOUS", "candidate": null,
    "candidates": [ {"id":"…","name":"Alpha Traders","clientType":"LIMITED_COMPANY","postcode":"W1A 1AA","emails":["a@b.co"],"registrationNumber":null,"clientReference":null}, … ],
    "matchedFields": ["name"], "confidence": 0.0, "reasons": ["MULTIPLE_CLIENT_MATCHES"]
  },
  "clientName": null, "version": 1
}
```

`clientMatching.candidates` is the **alternatives list** — the AMBIGUOUS case is exactly the pick-list the correction form offers. When the classification row is absent the body is `{documentId, status: "PENDING"}` (200), not a 500.

### 1.8 `GET …/{documentId}/history?limit=100` — sealed review trail

```jsonc
{ "documentId": "…", "events": [
    { "action": "document_review.approved", "resourceId": "…", "actorUserId": "…",
      "details": "{…}", "occurredAt": "…", "chainSeq": 3, "eventHash": "…" }
  ] }
```

Newest first, from the tamper-evident `audit_events` chain via `ReviewAuditRecorder.documentReviewHistory` (queue-scoped: only this document's `document_review.*` events; other documents' trails never mix in — asserted by test). Gate: the item must exist (404 otherwise, not an empty-but-200).

### 1.9 `GET …/{documentId}/preview` — original document bytes, inline

The document's ORIGINAL bytes for the review screen's inline viewer (pdf / image / docx / xlsx). `Content-Type` from the `files` row; `Content-Disposition: inline; filename="…"`; `Content-Length` set.

- 200 + bytes — normal.
- 404 `NOT_FOUND` — no queue item / unknown document.
- 404 `SOURCE_UNAVAILABLE` — the object is gone from storage (or storage unconfigured).
- **413 `PREVIEW_TOO_LARGE`** — the object exceeds the storage size cap; it is never streamed (honest code, never a 500).

This is the **capture-native preview decision** (user-approved, this phase): capture-service owns the document bytes end-to-end (its `files` row + storage + RLS scope), so the review screen's preview needs zero core-app surface. See `PHASE_5_IMPLEMENTATION_REPORT.md` §5 for the documented core-app inbox-preview gap and why it was not modified.

### 1.10 Auth negatives (all read endpoints)

| Probe | Result |
|---|---|
| no token / garbage token | 401 on every endpoint |
| valid token, another firm | 403 `UNAUTHORIZED_REVIEWER` (the acting firm owns no items/users there → fail-closed **before any row is read**) |
| read-only reviewer (`client_file:read`) | **200 on all eight read endpoints** — the read capability suffices; the write endpoints 403 |
| a document with no queue row | 404 on all six detail reads |

---

## 2. The reused decision endpoints (unchanged, now wired to the UI)

The Week-4 surface the Phase-5 frontend drives its actions on:

| Endpoint | Body | Effect | Errors |
|---|---|---|---|
| `POST …/{id}/claim` | — | PENDING → IN_REVIEW, seals `document_review.claimed` | 401/403/404/409 (not claimable when already decided) |
| `POST …/{id}/decision` | `{decision, assignedClientId?, assignedDocumentType?, assignedCategory?, notes?}` | Final decision APPROVED / CORRECTED / REJECTED; CORRECTED **requires ≥ 1 correction field** (400 otherwise); an `assignedClientId` must be a LIVE client of this firm (400 `INVALID_CLIENT_ASSIGNMENT` on cross-firm/unknown); CORRECTED-with-a-different-client seals an extra `CLIENT_REASSIGNED` audit event; CORRECTED hands off to filing | 409 `INVALID_REVIEW_STATE` re-deciding a final item |
| `POST …/{id}/approve` | — | Idempotent APPROVE: open → APPROVED + filing hand-off; already APPROVED → no-op success; REJECTED/CORRECTED → 409 | 401/403/404/409 |

**No Return-to-Pending** exists: the store's transition graph is PENDING→IN_REVIEW only, and every decision is FINAL. The UI therefore has no "return to pending" control (by design, §6).

The corrections (`/documents/{id}/corrections`) and filing (`/documents/{id}/file`, `/filing-location`) endpoints remain as built; staff-correction-workflow / automatic-filing UX is **Phase 6** and is not in this phase's scope (§9: do not implement).

---

## 3. Status & enum reference (frontend mirrors these)

- `ReviewStatus`: `PENDING, IN_REVIEW, APPROVED, CORRECTED, REJECTED` — `isOpen` = PENDING/IN_REVIEW; `isDecided` = APPROVED/CORRECTED/REJECTED.
- 9 `ClassificationCategory`: `IDENTITY_AML, ENGAGEMENT_LETTERS, SOURCE_FINANCIAL_RECORDS, COMPLIANCE_OUTPUTS, FILING_EVIDENCE, CLIENT_APPROVALS_SIGNATURES, WORKING_PAPERS, ADVICE_CORRESPONDENCE, INTERNAL_FIRM_RECORDS`.
- 16 `DocumentType`: `PASSPORT, DRIVING_LICENCE, SELF_CERTIFICATION, ENGAGEMENT_LETTER, BANK_STATEMENT, INVOICE, PAYROLL, VAT_RETURN, TAX_COMPUTATION, FILING_CONFIRMATION, SIGNED_APPROVAL, RECONCILIATION, TRIAL_BALANCE, ADVISORY_LETTER, EMAIL_CORRESPONDENCE, FIRM_POLICY`.
- Gate-reason tags (`ConfidenceEvaluator`): `MULTIPLE_CLIENT_MATCHES, NO_CLIENT_MATCH, LOW_CLASSIFICATION_CONFIDENCE, WEAK_CLIENT_MATCH, LOW_MATCHING_CONFIDENCE, POOR_OCR_QUALITY, METADATA_MISSING, METADATA_INCOMPLETE, CONFLICTING_EXTRACTED_DATA, NOT_CLASSIFIED, UPSTREAM_FAILED, UPSTREAM_MISSING`.

Corrections sent by the UI are validated against these enums server-side (invented `assignedDocumentType`/`assignedCategory` → 400), so the frontend offers only the known values.

---

## 4. Error-code table (the whole facade)

| Code | Body `error` | Raised when |
|---|---|---|
| 401 | `UNAUTHENTICATED` | missing/invalid JWT context on any endpoint |
| 403 | `UNAUTHORIZED_REVIEWER` | capability gate denied (sealed into the audit chain first) |
| 404 | `NOT_FOUND` | queue item / document unknown in this firm |
| 404 | `SOURCE_UNAVAILABLE` | preview object absent from storage |
| 413 | `PREVIEW_TOO_LARGE` | preview object over the storage size cap |
| 400 | `INVALID_CLIENT_ASSIGNMENT` | `assignedClientId` not a live client of the firm |
| 400 | `BAD_REQUEST` | other `require(...)` failures (CORRECTED with no correction, unknown type/category, bad bodies) |
| 409 | `INVALID_REVIEW_STATE` / `FILING_SOURCE` / `STATE_CONFLICT` | illegal transition / re-deciding a final item / not fileable |
| 500 | `INTERNAL` | unexpected (logged; no domain rejection should reach here) |
