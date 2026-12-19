# Sprint 4 — General Inbox OCR / NULL client_file_id / Classification→Confidence→Review Queue

**Date:** 2026-12-09 · **Branch:** `Sprint_4` · **Scope:** the three-issue implementation task
(General Inbox OCR integration — Mode A; NULL `client_file_id` backend fix; Classification →
Confidence → Review Queue verification). All backend/frontend suites green; live API legs
executed read-mostly; two runtime config gates identified but **not** changed (approval required).

---

## 1. Root cause and implementation summary

### Problem 1 — General Inbox OCR integration (Mode A)
**Root cause:** inbox documents land as firm-storage rows with `files.client_file_id = NULL`
(`upload_source='inbox'`, storage key `…/inbox/<docId>-<name>`), but the only OCR read surface
was the client-file-scoped `GET /client-files/{cfId}/documents/{docId}/extraction` — which had
no inbox variant and no inbox document listing. An inbox document with a finished OCR job (e.g.
live doc `19152d14…`, `extraction_results.status=SUCCESS`, `avg_confidence=0.8814`,
`document_processing_jobs.status=PROCESSED`) had **no frontend surface to display its text**.

**Implementation:**
- **New inbox read surface (core-app):**
  - `GET /api/v1/inbox/documents?includeDeleted=false` — the firm's unfiled documents
    (`client_file_id IS NULL`, tenant + firm scoped, newest first) — `InboxController.documents` →
    `DocumentOpsService.inboxDocuments`.
  - `GET /api/v1/inbox/documents/{documentId}/extraction` — the four-state OCR projection
    (`PENDING / PROCESSING / COMPLETED / FAILED`) + extracted text + per-page breakdown + OCR
    confidence + processing errors — `InboxController.extraction` → `DocumentOpsService.inboxOcrExtraction`
    (shared `buildOcrExtraction` query/derivation with the client-file endpoint).
- **Inbox authorization model:** active-account gate + verified tenant/firm context (JWT-bound via
  `AuthInterceptor` → `TenantContext`) + firm-ownership check (`doc.firmId == TenantContext.firmId`);
  filed documents (cf set) fall back to the object-level client-file grant — a NULL cf is a no-op
  on the grant check (`ClientFileService.enforceObjectGrant(null, …)` / `canAccess(null, …)`).
  `files_tenant_policy` RLS makes NULL-cf rows tenant-wide, so firm scoping is enforced in the query
  (`f.firm_id = :fid`), never assumed.
- **Frontend (clients/web):** `InboxTray` component (Extracted Text panel) wired into the
  `/inbox` page (General Inbox tray listing + OCR status per row + expandable panel); inbox API
  clients in `files.ts` (`inboxDocuments`, `inboxOcrExtraction`, `InboxDocumentResponse` with
  nullable `clientFileId`); 5 s polling that stops on a terminal state (COMPLETED/FAILED),
  reusing the `OcrStatusBadge` + `OcrTextTab` pattern.

### Problem 2 — NULL `client_file_id` backend bug
**Root cause:** `DocumentOpsService.requireDoc` mapped `row["client_file_id"] as UUID` — an NPE/500
for inbox docs (cf NULL). Also: the client-file extraction endpoint's `cfId` path param was never
cross-checked; recycle-bin/bulk listings assumed non-null cf.

**Implementation:**
- `DocRow.clientFileId` is now `UUID?` (nullable, documented); `DocRow.firmId` added;
  `toResponse()` emits nullable `clientFileId` (`DocumentResponse.clientFileId: String?`).
- `requireDoc` reads `f.firm_id`; inbox + filed docs both resolve without NPE.
- **cfId cross-check:** `ocrExtraction(documentId, clientFileId)` returns 404 "not in a client
  file" for an inbox doc and 404 "not found in this client file" for a doc belonging to a
  different cf — no 500.
- Recycle-bin / bulk listings + `restoreVersion`/`move`/`duplicate`/`purgeAll`/`restoreAll` NULL
  handling: inbox docs get clean 404s ("not available for General Inbox documents") instead of
  NPE; batch loops skip un-granted / NULL-cf rows.
- **Validation:** ownership via `tenant_id` + `firm_id` (the new `requireInboxAccess`), not
  event/row-trusted ids; 404/403 everywhere instead of NPE/500.

### Problem 3 — Classification → Confidence → Review Queue
**Finding: no code changes were required.** The full chain already exists and is idempotent:
`ClassificationMatchingService` publishes the `DOCUMENT_CLASSIFIED` pointer (gated on
`nexora.capture.classified-publish-enabled`, **off in live** — the single live blocker),
`ConfidenceEvaluationService` (group `capture-confidence`) evaluates via the documented
thresholds (`ConfidenceProperties`: auto-classify 0.90, auto-match 0.95, OCR-quality 0.70,
metadata-completeness 0.50 — **unchanged**), persists the confidence row (UNIQUE
`(tenant_id, document_id)` upsert, latest-wins), enqueues REVIEW_REQUIRED / UNMATCHED / AMBIGUOUS
into the review queue (refresh-while-open; a decided item is never re-opened), and
`FilingService` files APPROVED/CORRECTED into the FY folder → category subfolder (idempotent on
FILIED; fail-closed on no client / no FY / no grant).

**Verification:** new `ClassifiedPublishChainE2ETest` (embedded Kafka, real broker, **no mocks
for the event flow** — a stub only replaces the Python OCR toolchain) drives the entire chain
wire-to-wire with classified-publish **on**, plus a duplicate-event idempotency leg and an
AUTO_PROCESS leg. Thresholds and classification rules were checked, not changed.

---

## 2. Modified and newly created files

**Modified (backend):**
- `services/core-app/src/main/java/com/nexora/core/service/DocumentOpsService.kt` — nullable
  `DocRow.clientFileId` + `firmId`; `ocrExtraction(documentId, cfId)` cross-check;
  `inboxOcrExtraction`, `buildOcrExtraction`, `requireInboxAccess`, `inboxDocuments`;
  NULL-safe recycle-bin / bulk / version / move / duplicate / purge paths.
- `services/core-app/src/main/java/com/nexora/core/service/ClientFileService.kt` — nullable
  `enforceObjectGrant` / `canAccess` (NULL cf = no-op grant check after the unauthenticated +
  active-account gates); `accountIsActive`.
- `services/core-app/src/main/java/com/nexora/core/controller/ClientFilesController.kt` —
  `InboxController` gains the two new GET routes.
- `services/core-app/src/main/java/com/nexora/core/controller/DocumentsController.kt` — the
  extraction endpoint now passes the cfId path param through (previously ignored).
- `services/core-app/src/main/java/com/nexora/core/dto/DocumentDto.kt` —
  `DocumentResponse.clientFileId: String?`.

**Modified (frontend):**
- `clients/web/src/lib/api/files.ts` — `InboxDocumentResponse`, `inboxDocuments`,
  `inboxOcrExtraction`.
- `clients/web/src/features/workspace/FirmDashboard.tsx` — inbox upload now invalidates the
  tray queries; `/inbox` page renders `InboxTray`.

**New:**
- `clients/web/src/features/workspace/InboxTray.tsx` — the General Inbox tray + Extracted Text
  panel (PENDING/PROCESSING/COMPLETED/FAILED, 5 s poll until terminal, per-page breakdown,
  confidence, retry-on-error).
- `services/core-app/src/test/java/com/nexora/core/service/InboxOcrExtractionServiceTest.kt`
  — 9 tests: inbox four-state, filed-doc grant fallback, missing-doc 404, client-file endpoint
  cross-checks (inbox doc → 404, wrong cf → 404, own cf → COMPLETED).
- `services/capture-service/src/test/java/com/nexora/capture/ClassifiedPublishChainE2ETest.kt`
  — the P3 full-wire chain test (below) + duplicate-idempotency + AUTO_PROCESS.

---

## 3. Database migration details

**None.** The schema already carries the nullable `client_file_id`, the `document_confidence`,
`document_review_queue`, `document_classification`, `document_filing` tables and their UNIQUE
`(tenant_id, document_id)` idempotency indexes. No new columns/tables/indexes; the NULL fix is
pure service-layer.

---

## 4. API endpoint documentation

| Endpoint | Auth | Response |
|---|---|---|
| `GET /api/v1/inbox/documents` | Bearer (`client_file:read` capability) | `200` array of unfiled docs (`clientFileId: null`), newest first; `401` no token; `403` capability/account. |
| `GET /api/v1/inbox/documents/{documentId}/extraction` | Bearer (same gate + firm-ownership) | `200` `{documentId, version, status: PENDING\|PROCESSING\|COMPLETED\|FAILED, ocrStatus, lastError, totalPages, failedPages, avgConfidence, methodCounts, combinedText, pages[], extractedAt, enqueuedAt}`; `404` unknown/foreign doc; `403` deactivated account. |
| `GET /api/v1/client-files/{cfId}/documents/{docId}/extraction` | Bearer + object grant | unchanged four-state shape; **now 404** when the doc is not in this cf (inbox doc or wrong cf). |

Both new routes are registered under the `/api` proxy (no frontend proxy change) and the RLS
policies (`files_tenant_policy`, `extraction_results_tenant_policy`,
`document_processing_jobs_tenant_policy`) apply to every read.

---

## 5. Kafka event-flow verification

```
nexora.documents.captured ─▶ OCR pipeline (capture-service) ─▶ extraction_results + jobs
   │  (outbox-dispatched by core-app — deferred PENDING while outbox.kafka-enabled=false)
   ▼
nexora.documents.ocr-completed (group capture-service → metadata; group
   capture-classification → classification/matching + PUBLISHES the pointer)
   ▼
nexora.documents.classified (gated: nexora.capture.classified-publish-enabled)
   ▼
confidence evaluation (group capture-confidence) → document_confidence row +
   document_review_queue (REVIEW_REQUIRED / UNMATCHED / AMBIGUOUS only) + audit
   ▼
FilingService (APPROVED / CORRECTED) → FY folder → category subfolder → document_filing row
```

**Verified wire-to-wire** in `ClassifiedPublishChainE2ETest` (embedded Kafka, classified-publish
ON, inbox doc `client_file_id NULL`):
1. weak composite match (score ≈ 0.62, in the documented 0.50–0.80 review band) →
   REVIEW_REQUIRED → **exactly one** classification row + one confidence row + one open queue
   item (+ `document_review.enqueued` audit) → reviewer approval (auto-file OFF default → PENDING
   filing intent) → explicit trigger → **FILIED** into `FY 2024-2025/Source Financial Records`
   (the document's `folder_id` moved; the storage object untouched).
2. **Duplicate events:** two capture occurrences of the same document → one row at every stage
   (UNIQUE `(tenant_id, document_id)` upserts; the queue item refreshes while open; latest-wins
   `ocr_event_id` = the second occurrence).
3. **AUTO_PROCESS:** exact match + complete metadata (≥ 0.50 completeness of the 7 key fields)
   → `AUTO_PROCESS` confidence row, **no** queue item, **no** filing.
4. **FAILED OCR** is a terminal job failure — never published to the completed topic
   (`OcrCompletedPipelineE2ETest` covers this leg).

---

## 6. Backend and frontend test results

| Suite | Result |
|---|---|
| `:services:core-app:test` (29 test classes incl. new `InboxOcrExtractionServiceTest` — 9 tests) | **BUILD SUCCESSFUL** (all green) |
| `:services:capture-service:test` (34 test classes, incl. new `ClassifiedPublishChainE2ETest` — 3 tests) | **278 tests, 0 failures, 0 errors, 3 self-skips** (`RealOcrPipelineTest` without `OCR_PYTHON`/`OCR_TESSERACT`) |
| `clients/web` `npx tsc --noEmit` | **clean** |
| `clients/web` `npx vitest run` (14 files, 87 tests) | **PASS** |

No test was altered to weaken an assertion; the two existing suites
(`DocumentOpsServiceTest`, `DocumentPreviewServiceTest`) had their `stubDoc` row maps gain the
new `firm_id` column and the SQL matchers widened to the new `requireDoc` select list — a
signature update, not a behavior change.

---

## 7. Mode A / Mode B E2E results (live)

Live services: capture-service `:8085` (running), core-app `:8080` (restarted with the new code
this session), identity-service `:8082` (started this session). Authentication via the
identity-service OTP login (dev-mode code echo), no token minted from the shared secret.

**Mode A (General Inbox):**
- `GET /api/v1/inbox/documents` → 200, firm's unfiled docs with `clientFileId: null`
  (21 unfiled rows in the test firm).
- `GET /api/v1/inbox/documents/19152d14-…/extraction` → **200 COMPLETED** (previously NPE/500;
  the stuck doc from the original investigation now resolves: `ocrStatus=SUCCESS`,
  `avgConfidence=0.8814`, page 1 text present).
- **Fresh inbox upload** (`POST /api/v1/inbox/upload`, no cf) → **201**, `clientFileId: null`,
  `captureStatus=CAPTURED`; appears in the listing immediately. The capture event is currently
  **deferred in the outbox** (`last_error = "kafka outbox disabled; deferred"`) — the live OCR
  leg of a *fresh* upload cannot complete until the outbox Kafka gate is enabled (see §8);
  the OCR → … → filing tail of the identical flow is proven wire-to-wire by the P3 chain test.
- Cross-firm inbox doc → **404** (no leak); no token → **401**; unknown id → **404**.

**Mode B (client files regression):**
- Filed doc via its own cf (`GET /client-files/{cf}/documents/{doc}/extraction` with a
  grant-holding user) → **200 COMPLETED** (Tesseract page text, confidence 0.8657) — unchanged.
- Filed doc via a **different** cf → **404** (the new cross-check, previously NPE/500).
- Inbox doc via any cf endpoint → **404** "not in a client file".
- User without a grant on the cf → **403** `FORBIDDEN` (object-grant gate intact).

**P3 live state (read-only):** 24 classification rows / 16 confidence rows / 5 review-queue
rows (PENDING — untouched, per the standing constraint) / 0 filing rows. The 16 vs 24 gap is
exactly the classified-publish gate: documents classified before the flag existed (or on the
off-flag live service) have classification rows but no downstream confidence/queue rows.

**P3 live leg (after the config approvals in §8 were granted):**
- Re-upload of the valid statement to the same inbox document (`b5858c34`, now version 2) →
  201 → outbox dispatch → `nexora.documents.captured` → **OCR SUCCESS** (1 page, 8 ms).
- Live classification: `CLASSIFIED / UNMATCHED` (0 client fields matched — expected for this
  test PDF's company name against the firm's client register) → **classified pointer published**
  (the previously-gated hop) → live confidence: `UNMATCHED` (class=0.5, match=0.0) →
  **new review-queue item enqueued** (queue 5 → 6; all 6 PENDING — the 5 pre-existing rows
  untouched, per the standing constraint).
- `GET /api/v1/inbox/documents/b5858c34-…/extraction` → **200 COMPLETED** (`ocrStatus=SUCCESS`,
  `avgConfidence=1.0`, combined text of the 3 statement lines) — the four-state surface the
  frontend tray polls now returns a terminal state for a *fresh* upload.
- Outbox fully drained: 86 `document.captured` events SENT, **0 deferred**.

---

## 8. Remaining blockers and configuration requirements

Two independent runtime gates blocked the **live** end-to-end tail. Both were identified under
the task's "Do not modify production configuration automatically" rule, then **approved and
applied** (user sign-off, 2026-12-09) and verified live — see the P3 live leg in §7. No
business thresholds were touched. No migrations required.

1. **`CAPTURE_CLASSIFIED_PUBLISH_ENABLED=true`** — applied on the live capture-service
   (`:8085`, restarted this session). This is the single switch for the
   classification → confidence → review-queue → filing chain. Evidence it was the right change:
   the `ClassifiedPublishChainE2ETest` runs the identical flow with the flag on, and after
   the flip the live fresh upload produced `CLASSIFIED / UNMATCHED` → published classified
   pointer → `UNMATCHED` confidence → a new review-queue item.
2. **`HAAKWS_OUTBOX_KAFKA_ENABLED=true`** — applied on the live core-app (`:8080`, restarted
   this session). The outbox no longer defers `document.captured` events; it drained to
   **86 SENT / 0 deferred**, and a fresh inbox upload reached OCR → extraction → the P3 chain
   end-to-end. (Both flags are dev defaults-off; enabling them on the shared dev broker is the
   intended wiring — they are runtime settings, applied here only after sign-off.)

Secondary (out of scope this task): the live PENDING review-queue items (now 6, all PENDING)
and any live filing decisions remain human work — no approval/correction/filing decisions were
issued from this task; the 5 pre-existing PENDING rows were not mutated.

---

*Prepared as the Sprint-4 deliverable set for the three-issue task. All code is on `Sprint_4`,
uncommitted (working tree above), mirroring the Phase 5 convention of committing after the
live leg is signed off.*
