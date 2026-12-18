# PHASE 5 — Test Cases

Phase 5 verifies three layers: the **backend read surface** over the real service graph (H2 + real `ReviewQueueService`/stores + the real `JwtContextFilter`, no broker), the **decision lifecycle** (reused Week-4 paths, re-asserted), and the **frontend screens** (API layer mocked, real QueryClient). Security — unauthorized and cross-tenant — is asserted at both layers, per the brief's §7–§8.

---

## 1. Backend — `ReviewStaffApiExtendedTest` (17 tests, MockMvc over the real service graph)

The `test` profile keeps the Kafka listeners idle (this suite **cannot** join a live consumer group — the E2E trap), so these run against real H2 + the real service/store/filter graph; the only faked collaborator is `FakeDocumentStorage` (the `test`-profile `@Primary` stand-in that drives the preview bytes).

| # | Test | Asserts |
|---|---|---|
| 1 | `the worklist pages against the filtered total` | default `size=20`; `page=1&size=1` returns the 2nd item; an out-of-range page still reports the **filtered** total with an empty page |
| 2 | `an empty filtered worklist returns zero total and no items` | `search` that matches nothing → `total=0`, `items=[]` |
| 3 | `every worklist filter narrows the same tenant-firm set` | each of `docType`, `category`, `client` (id, with the resolved `suggestedClientName` in the row), `search`, `reason` (ILIKE), `minConfidence` (hits **either** scale — 2 items clear 0.95), date range `from/to`, and `status` each narrow correctly; decided items are excluded from the open default |
| 4 | `the clients endpoint returns this firm's live client names only` | `/review-queue/clients` returns this firm's 3 clients; a token of **another firm** → 403 (never this firm's clients) |
| 5 | `original document info resolves the files row and client names` | `/document`: mime/size, `clientFileId` NULL + `inGeneralInbox=true` for an inbox doc, resolved `suggestedClientName` |
| 6 | `ocr-text returns the latest extraction combined text` | `/ocr-text`: status/combinedText/totalPages/methodCounts; a no-token call → 401 (auth gate first) |
| 7 | `metadata returns the structured extraction and provenance` | `/metadata`: parsed `metadata.vatNumber`/`totalAmount` + `provenance.provider` |
| 8 | `classification returns the result with every viable client alternative` | `/classification`: `AMBIGUOUS` result, 2 `candidates` (the alternatives), `matchedFields` |
| 9 | `history returns only this document's sealed review events` | `/history`: 3 events, **newest first**, and a second document's trail does **not** mix in |
| 10 | `preview streams the original bytes inline with the file mime` | 200 + exact bytes + `application/pdf` + `Content-Disposition` + exactly 1 storage fetch |
| 11 | `a preview of an oversized object is a 413, not a 500` | over-cap object → HTTP 413 `PREVIEW_TOO_LARGE` |
| 12 | `a preview whose object is gone from storage is a 404` | missing object → 404 `SOURCE_UNAVAILABLE` |
| 13 | `a read-only reviewer can use every new read endpoint` | `client_file:read` (no write) → **200 on all 8 read endpoints** (read capability suffices) |
| 14 | `a user of another firm is denied the whole read surface` | cross-firm token → **403** on the worklist, detail and preview (fail-closed before any row read) |
| 15 | `a missing or garbage token is a 401 on the read surface` | no token / `Bearer junk` / missing on preview → **401** |
| 16 | `the new read endpoints 404 for a document with no queue item` | all six detail reads → **404** for a `files` row with no queue item (admission is the queue row, not the files row) |
| 17 | `a CORRECTED decision with no correction is a 400 and reject stays supported` | `CORRECTED` with no correction field → 400; `REJECTED` → 200 final; re-deciding the final item → **409** |

Supporting (already present, re-run green in the module):
- `ReviewStaffApiTest` — the Week-4 decision lifecycle (claim/decide/approve idempotency + audit seal) over HTTP.
- `DrainClaimFunctionSmokeTest` — the H2 drain/claim path (2 native-PG bugs fixed 2026-12-08) plus the `schema-h2.sql` / `ExtractionResultStore` / `DataSourcesConfig` updates from this phase's H2 seeding.
- `ReviewQueueServiceTest` — service-level claim/decide/approve + the gates.

## 2. Frontend — `ReviewQueue.test.tsx` (11 tests) and `StaffDashboard.test.tsx` (2 tests)

Seam: `lib/api/review` mocked (the API layer is the seam, mirroring `StaffClientDetail.test.tsx`), real `QueryClient` (retry off), `auth/store` mocked with the STAFF permissions, preview-heavy deps (`mammoth`/`xlsx`) mocked, toasts faked, `URL.createObjectURL` stubbed for the blob lifecycle.

**List (`ReviewQueuePage`)**
| # | Test | Asserts |
|---|---|---|
| L1 | lists database-backed rows | server-resolved client name, both confidence values (kept separate), the raw gate-tag reason, the status badge, the filtered-count line |
| L2 | sends the filters as the backend query params | Client filter sends the **id** (`c-2`), never a name; `minConfidence` sent as the number |
| L3 | paginates against the filtered total | Next → `page=1`, "Page 2 of 3 · 45 documents" |
| L4 | empty state | `total: 0` → "Queue is clear" |
| L5 | 403 on list | the collapsed error shows the permission detail + a Retry (not a silent blank) |

**Detail (`ReviewQueueDetailPage`)**
| # | Test | Asserts |
|---|---|---|
| D1 | 404 not-in-queue | unknown item → "Document not in the queue" + back link |
| D2 | classification/alternatives/confidence/history sections | CLASSIFIED + evidence; the AMBIGUOUS alternatives list (2) with candidate detail; the two confidences + overall decision; the raw reason; the sealed trail (`document_` prefix stripped) newest-first |
| D3 | OCR + metadata panels | the combined text, method badge, the extracted fields (year, amount) |
| D4 | claim + reject | "Open review" → `claim(docId)`; reject-with-reason → `decision: REJECTED` + notes payload |
| D5 | CORRECTED needs a correction | save button disabled with no change; picking a different client (from the alternatives) → `decision: CORRECTED` + `assignedClientId` |
| D6 | approve | "Confirm and approve" → `approve(docId)` + success toast |

**Dashboard (`StaffDashboard`)** — the "Open review queue" CTA renders the live open-count from `reviewApi.list({size:1}).total` (the mock count is gone); empty-assignment state renders the zero-queue count.

## 3. Security matrix (the brief's §7–§8, both layers)

| Probe | Backend result | Frontend handling |
|---|---|---|
| no / garbage token | 401 | `authClient` 401 → refresh/re-auth |
| valid token, wrong firm | 403 `UNAUTHORIZED_REVIEWER` (fail-closed, before any row) | the CTA/rows never render other-firm data |
| read-only role, read endpoints | 200 on all 8 | actions hidden (no write cap) |
| read-only role, a decision | 403 | the action cluster is gated on `canWrite` |
| document with no queue row | 404 on all six detail reads | "Document not in the queue" panel |
| cross-firm / unknown `assignedClientId` on CORRECTED | 400 `INVALID_CLIENT_ASSIGNMENT` | the picker only offers this firm's live clients / alternatives |
| re-deciding a final item | 409 `INVALID_REVIEW_STATE` | post-success the item leaves the open worklist |
| Client id from unvalidated input | **never trusted** — the backend resolves the firm-scoped name; the UI sends the id, the backend validates the firm scope | — |

## 4. Live verification (read-only)

See `PHASE_5_CONNECTIVITY_REPORT.md`: the 5 live PENDING rows are read (list + filters, detail, all six detail reads, `/review-queue/clients`, preview bytes for an inbox doc and the AMBIGUOUS viyam-file doc), plus the 401/403/cross-tenant negatives. **No decision is issued and the 5 rows stay PENDING** — the decision flows are proven by the H2 MockMvc suites, not by mutating live data.
