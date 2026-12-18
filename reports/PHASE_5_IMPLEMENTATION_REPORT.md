# PHASE 5 — Review Queue Integration
## Implementation Report

**Branch:** `Sprint_4` · **Date:** 2026-12-10 · **Author:** Akash Singh (with Claude Code)
**Verdict:** **PASS** — the review-queue data on the frontend now comes from the real capture-service facade backed by the database; the Sprint-4 session mock is deleted and the frontend is no longer mock-driven.

---

## 1. What the brief asked for, and what already existed

The brief (§3–§6) wires the existing Review Queue frontend to the real backend: a paged/filterable worklist, a per-document detail screen (sections A–H), and the review actions (Open / Reject / Save-changes / Confirm), with auth/tenant/firm/ownership/role validation and no leakage of documents to unauthorized users.

The capture-service **staff facade + services + stores already existed** (Week 4 / Phase 4): the decision lifecycle (`/claim`, `/decision`, `/approve`, corrections, filing), `ReviewQueueService`, `DocumentReviewQueueStore`, the capability gates (`ReviewAuthorization`), and the JWT-only tenancy binding (`JwtContextFilter`). Phase 5 did **not** duplicate that logic. It added the **read surface** the screens need and the frontend that consumes it:

| Concern | Status | Where |
|---|---|---|
| Paged, filterable worklist (9 filters, paged) | **NEW** | `DocumentReviewQueueStore.listPage` + `ReviewQueueService.listPage` + `GET /review-queue` |
| Firm client-name map (labels + Client filter) | **NEW** | `ReviewQueueService.batchClientNames` + `GET /review-queue/clients` |
| Per-document original info | **NEW** | `ReviewQueueService.documentInfo` + `GET …/document` |
| Per-document OCR text | **NEW** | `ReviewQueueService.ocrText` + `GET …/ocr-text` |
| Per-document metadata | **NEW** | `ReviewQueueService.extractedMetadata` + `GET …/metadata` |
| Classification + alternatives | **NEW** | `ReviewQueueService.classification` + `GET …/classification` |
| Per-document review history | **NEW** | `ReviewQueueService.documentReviewHistory` + `GET …/history` |
| Inline document preview bytes | **NEW** (capture-native) | `ReviewQueueService.previewDocument` + `GET …/preview` |
| Decision actions (claim/decide/approve) | **REUSED, unchanged** | Week-4 `ReviewQueueService.decide/approve/claim` + `/claim`,`/decision`,`/approve` |
| Frontend API module | **NEW** | `clients/web/src/lib/api/review.ts` |
| Frontend screens (list + detail A–H + actions) | **REWROTE the Sprint-4 mock** | `clients/web/src/features/workspace/ReviewQueue.tsx` |
| Mock data module | **DELETED** | `clients/web/src/features/workspace/reviewQueueData.ts` |

No OCR / metadata / classification / client-matching / identity-service code was modified (§9). The per-document reads are **read-only projections** of rows the pipeline already wrote (`extraction_results`, `document_metadata`, `document_classification`, `audit_events`, `files`); they parse and return, never recompute.

## 2. Design decisions

**Gate-first-then-`withContext`.** Every facade method calls its capability gate (`requireReadable` / `requireQueueItem` / `requireDecider`) *standalone* and then runs the store read inside a fresh `withContext(tenantId, firmId){…}`. Nesting the gate inside the read's `withContext` would let the `withContext`'s `finally` clear the acting tenant mid-call, producing a spurious 400 "no acting tenant bound." This is the invariant that keeps every read both capability-gated and tenant-correct.

**Consistent 404 on the detail reads.** `documentReviewHistory` and `previewDocument` were tightened to gate on `requireQueueItem` (not just `requireReadable`): a document with *no queue row in this firm* is a 404 on all six per-document reads, not a 200-with-empty-body. This matches the "do not expose documents to unauthorized users" rule — a stray `files` row alone is not addressable; the queue item is the admission ticket.

**Client names are server-resolved, never frontend-guessed (§7).** The worklist rows carry client **ids**; their **names** come from `batchClientNames` (the firm's live `clientsForFirm` map, RLS-scoped) embedded in the paged response and served separately at `/review-queue/clients`. The UI's Client filter dropdown lists names but sends **ids** to the backend, and every row label is a backend-returned name. A user of another firm receives that firm's (empty) map or a 403 — never this firm's clients.

**Preview: capture-native (user-approved).** The review screen's inline viewer fetches the document's original bytes from capture-service (`GET …/preview`), which owns the `files` row + storage + RLS scope end-to-end. This required **zero core-app changes** (the §9 constraint). The honest failure codes are 404 (unknown/gone) and 413 (over the size cap — never streamed, never a 500). See §5 for the documented core-app gap.

## 3. Frontend

- **`lib/api/review.ts`** — the API seam: every facade call on the shared `authClient` (Bearer + 401 auto-refresh), the backend enums/types mirrored 1:1, the `reviewListQuery` URL builder (statuses repeated as `status=`, client sent as the id), and `previewKindOf` / `parseJson` helpers. Vite proxies `/api/v1/staff` → `:8085`.
- **`ReviewQueue.tsx`** — rewritten. `ReviewQueuePage`: the 8 filters + search + pager over `reviewApi.list`, a separate `reviewApi.clients` query feeding the Client dropdown and row labels, and the 9-column rows (Document / Client / Category / Doc type / Confidence (two values) / Reason / Uploaded / Status / View). `ReviewQueueDetailPage`: six parallel per-document queries, sections A–H (preview, OCR, metadata, classification + alternatives, client, confidence + reason, history) and the actions — Open review (claim, PENDING only), Reject (inline reason card), Save changes (CORRECTED, ≥1 correction), Confirm (approve). **No Return-to-Pending control** (the store has no PENDING-return transition; decisions are final). `canWrite` gates the action cluster on `client_file:write | clients:write`; read-only roles see a note instead.
- **`review-queue.css`** — Phase-5 additions (filter bar, wide 9-col grid, pager, detail grid, preview viewers, OCR text, confidence bars, history timeline, reject card, correction grid, responsive blocks).
- **`StaffDashboard.tsx`** — the "Open review queue" CTA now shows a live open-count from `reviewApi.list({size:1}).total` (the Sprint-4 mock count is gone).
- **`reviewQueueData.ts`** — deleted. No live importers remain.

## 4. Authorization / tenancy model (the "do not expose" guarantee)

- **Tenancy from the JWT only.** `JwtContextFilter` verifies the identity-issued HMAC Bearer token and binds `jwt.tenant` / `jwt.firm` / `jwt.user` / `jwt.role`. The controller reads these attributes exclusively (`actingTenant/actingFirm/actingUser` are `requireNotNull` guards → 401 when absent). **No `X-*` header is trusted** — a caller cannot smuggle another tenant/firm.
- **Capability gates on every call.** Reads need `client_file:read|client_file:preview|client_file:download`; decisions need `client_file:write|clients:write` (or `*`). A denial is sealed into the audit chain *before* the 403 is returned.
- **RLS + tenant-scoped SQL preserved.** All store reads bind the acting tenant+firm (`withContext`); `clientsForFirm` and the pipeline stores are RLS-scoped. Existing RLS was not weakened.
- **Ownership of a corrected client is validated.** A CORRECTED decision's `assignedClientId` must resolve to a **live client of this firm** (`findClient` firm-scoped), else 400 `INVALID_CLIENT_ASSIGNMENT` — cross-firm / unknown / deleted ids are rejected fail-closed.

## 5. Dependency documented (not modified) — the core-app inbox-preview gap

The capture preview is capture-native by design (§2). The **core-app** document-preview path (`DocRow` with a non-null `clientFileId` + `enforceObjectGrant`) has **no general-inbox preview route**: inbox documents carry `client_file_id = NULL`, so a core-app inbox preview would have no client-file grant to enforce against. **Decision (user-approved): leave core-app untouched** and serve the review screen's preview from capture-service, which already owns the bytes and the firm-scoped `files` row. This satisfies §9 ("If core-app changes are necessary, document the dependency and request approval before modifying it") — the dependency is documented here; **no core-app change was made or requested for Phase 5**.

A *later* core-app inbox-preview surface (a `client_file_id = NULL` read path that enforces firm/tenant scope instead of a client-file grant) is a **follow-up**, not a Phase-5 deliverable — it would let the non-review document UIs preview inbox docs too. Tracked in `PHASE_5_TODO.md`.

## 6. What is NOT in this phase (per §9)

- **No staff-correction-workflow / automatic-filing / search-indexing UX** (Phase 6). The corrections and filing *endpoints* exist and are untouched; Phase 5 does not build their dedicated screens.
- **No OCR / metadata / classification / client-matching / identity-service changes.** Reads only.
- **No Return-to-Pending** (the store's transition graph is PENDING→IN_REVIEW only; decisions are final).

## 7. Verification

- **Backend:** the capture-service suite (274 tests) is green, including the 17-test `ReviewStaffApiExtendedTest` that exercises the new read surface over the real service graph (H2 + real `ReviewQueueService`/stores + the real `JwtContextFilter`), and the `DrainClaimFunctionSmokeTest` / `schema-h2` updates. See `PHASE_5_TEST_EXECUTION_REPORT.md`.
- **Frontend:** `ReviewQueue.test.tsx` (11 tests) renders the screens with the API layer mocked and a real QueryClient; the full `vitest` suite (82 tests) and `tsc` are clean. See `PHASE_5_TEST_EXECUTION_REPORT.md`.
- **Live connectivity:** the strictly-read-only verification against the running backend (GETs + auth negatives only; the 5 live PENDING rows stay PENDING). See `PHASE_5_CONNECTIVITY_REPORT.md`.
