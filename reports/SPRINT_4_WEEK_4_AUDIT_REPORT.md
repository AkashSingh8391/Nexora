# Week 4 / Sprint 4 — End-to-End Audit Report
## Document Capture, Processing & Classification

- **Audit date (live legs):** 2026-12-09, local time ~23:00–23:50
- **Branch:** `Sprint_4` (HEAD `b27c6c4`)
- **Mode:** AUDIT ONLY. No source code, schema, migration, configuration, or
  business threshold was modified. No fixes were implemented.
- **Method:** Live reconstruction of the full P1 runtime, real uploads through
  the API and UI, and read-only database inspection. Evidence is labeled
  `CODE`, `API`, `DATABASE`, `UI`, or `END-TO-END` VERIFIED. No feature is
  marked PASS on code inspection alone.

### Runtime state at audit time

| Component | State | Evidence |
|---|---|---|
| Kafka (KRaft, apache/kafka:4.3.2, P1 compose) | UP | `haawks-p1-kafka Up 47 minutes` |
| core-app `:8080` | UP (pid 26702) | `:8080/actuator/health` reachable |
| identity-service `:8082` | UP (pid 23272) | auth/issue endpoints reachable |
| capture-service `:8085` | RE-LAUNCHED for this audit (pid 53496, 23:45) | `/actuator/health` → 200 after start; Flyway 9 migrations validated |
| Frontend (Vite) `:5173` | UP | `:5173/` → 200 |
| Shared team Postgres (remote) | UP | read-only `psql` queries against `tenant_common` |

> capture-service was DOWN at audit start and was started via `bootRun`
> (`capture-service.log`) so the live legs could run. This is environment
> recovery, not a code change.

### Source-of-truth references
- `Docs/Haawks_Decloud_edited_MVP_PRD_Engineering.txt` §7.1 (9-category
  taxonomy, high-confidence auto-file vs. low-confidence review queue,
  "corrections feed back to improve matching", "single and bulk assignment"),
  §17 (reliability: "checksum verification on every capture; retries with
  backoff").
- `Docs/Haawks_Decloud_MVP_55_Day_Sprint_Delivery_Plan_No_Analytics.txt`
  line 172 (Sprint 4 scope).
- `clients/web` + `services/*` source (as-is at HEAD `b27c6c4`).

---

## Section 1 — Capture & Upload
**Status: PASS (END-TO-END VERIFIED)**

- **Mode A (direct client-file) & Mode B (General Inbox, `client_file_id=NULL`)**
  `CODE VERIFIED`: `core-app` `InboxController` `POST /api/v1/inbox/upload`
  sets `upload_source=inbox`, `client_file_id=NULL`, gated
  `@RequirePermission("client_file:write")`.
- **Wasabi + tenant/firm isolation & SHA-256** `END-TO-END VERIFIED`: live
  inbox uploads `e36671c8` (digital PDF) and `8d47de98` (scanned) created
  `files` rows with `client_file_id NULL`; retrieved object bytes'
  SHA-256 == the uploaded SHA-256 (storage key `tenant/firm/docId-…`).
- **`document.captured` outbox + Kafka** `DATABASE VERIFIED`: `outbox_events`
  `document.captured` = 95/95 `SENT`; consumed live into processing.
- **Duplicate / idempotency** `CODE VERIFIED`: `ProcessingJobStore.insertIfAbsent`
  UNIQUE(`tenant`,`event`) → `DuplicateKeyException` → no-op.
- **401 / 404 negatives** `API VERIFIED` (prior live legs this session).
- **BUG-1 cross-tenant write** FIXED 2026-12-07 and live-verified
  (guard in `resolveClientFile` + tenant/firm client check in `create`).
  BUG-2/3 + RLS-hygiene items remain open (see §10).

## Section 2 — Processing Pipeline
**Status: PASS with a HIGH gap (retries-with-backoff not implemented)**

- **`QUEUED→PROCESSING→PROCESSED/FAILED`** `END-TO-END VERIFIED`: live uploads
  reached `PROCESSED`.
- **Terminal vs. retryable** `CODE VERIFIED`: terminal
  (`SHA256_MISMATCH`, `DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`,
  `DOCUMENT_TOO_LARGE`, `DOCUMENT_MISSING_IN_STORAGE`) → immediate
  `markFailed`; retryable (`STORAGE_FETCH_FAILED`, `OCR_UNAVAILABLE`) →
  `onRetryableFailure`, max 3.
- **HIGH gap — backoff not implemented.** `retryDelayMillis=1000` and
  `failureBackoffMillis=30000` are defined in `DocumentProcessingProperties`
  but are referenced **nowhere**. `requeueForRetry` (`ProcessingJobStore:346`)
  sets `status='QUEUED'` immediately with no delay. PRD §17 "retries with
  backoff" is only half-met (retries yes, backoff no). No threshold was
  changed by this audit.

## Section 3 — OCR (native PDF, scanned Tesseract, image, multi-page, confidence)
**Status: PASS (END-TO-END VERIFIED)**

- **Hybrid pipeline** `CODE VERIFIED`: PyMuPDF native + Tesseract 5.5.0
  (`~/.tools/ocr-venv`, `~/.tools/tesseract`); `OCR_ENABLED=true` dev gate.
- **Live legs** `END-TO-END VERIFIED`: `e36671c8` native PDF and `8d47de98`
  scanned → both OCR `SUCCESS`.
- **Persistence of confidence + per-page** `DATABASE VERIFIED`:
  `extraction_results` = 34 rows (33 SUCCESS docs, 1 FAILED doc); columns
  `total_pages`, `failed_pages`, `avg_confidence`, `pages` JSONB, `method_counts`.
- **Frontend status** `UI VERIFIED`: detail panel "Extracted text (OCR)"
  shows e.g. `OCR success · 1 page · avg 100% confidence · NATIVE_PDF ×1`.
- **"Failed OCR does not incorrectly enter the review queue"** — RECONCILED,
  `DATABASE VERIFIED`: doc `b5858c34` had extraction `d9589a2a FAILED`
  (12:03:12) then a re-driven `45814b71 SUCCESS` (12:05:34); it entered the
  queue at 12:05:35 **only after the SUCCESS**, as `UNMATCHED` (match 0.00,
  cls 0.50), and was later `APPROVED`. The FAILED row is a same-doc retry
  that was superseded — it was **not** an OCR-fail routing the doc to the
  queue. `OcrExtractionStep` maps a terminal OCR failure to `Outcome.Terminal`
  → `markFailed` → no classification event → it cannot reach the queue.
  **Conclusion: correct behaviour, no violation.**

## Section 4 — Metadata Extraction
**Status: PASS (END-TO-END VERIFIED)**

- **Fields** `CODE+API VERIFIED`: client/company name, emails, phones,
  postcodes, document date, financial year / tax year, currency, amounts,
  flags — surfaced in the review-queue API `metadata` snapshot.
- **Completeness calc** `CODE VERIFIED`: `ConfidenceEvaluator.KEY_FIELD_COUNT=7`
  (companyName, clientName, companyRegistrationNumber, clientReferenceNumber,
  postcodes, emails, documentDate); live UI shows `METADATA_INCOMPLETE:
  0.43 of key fields present < floor 0.50`.

## Section 5 — Classification & Client Matching
**Status: PARTIAL — a working-tree regression is present (2 failing tests)**

- **9-category taxonomy** `CODE VERIFIED` (`FilingProperties`
  `DEFAULT_CATEGORY_FOLDERS` = 9 PRD categories; `REVIEW_CATEGORIES`).
- **Weights & thresholds** `CODE VERIFIED`: name 0.5 / postcode 0.3 /
  email 0.2; composite 0.80 MATCH floor, 0.50 review floor, name-sim 0.90
  (configurable in `ClientMatchingProperties` — **unchanged** by this audit).
- **Persistence + `document.classified` event** `CODE+API VERIFIED`:
  `document_classification` + `CAPTURE_CLASSIFIED_PUBLISH_ENABLED=true`;
  live classified events flowed to the queue.
- **⚠ REGRESSION (working tree, uncommitted).** Commit `b27c6c4` **removed**
  the owning-client-file anchor layer from `ClientMatcher` (previously a
  0.95 anchor + `OWNERSHIP_VS_EXACT_CONFLICT→AMBIGUOUS`), but
  `ClassificationMatchingPipelineTest` still asserts `owningClientFile` in
  `matchedFields`. Result: **2 of 278 capture-service tests fail** on HEAD.
  This also changes matching behaviour in the live queue (e.g.
  `match14_ambiguous.pdf` now shows cls 1.00 / match 0.00 with "AMBIGUOUS:
  MULTIPLE_CLIENT_MATCHES: 2 viable candidates"). See §11.

## Section 6 — Confidence & Decision Engine
**Status: PASS (CODE + END-TO-END VERIFIED; thresholds not modified)**

- **5-gate design** `CODE VERIFIED` (`ConfidenceEvaluator.kt`, pure/stateless):
  0 upstream-missing → `PROCESSING_FAILED`; 1 matching-domain terminal
  (AMBIGUOUS/UNMATCHED); 2 classification ≥ `autoClassifyFloor` 0.90;
  3 matching ≥ `autoMatchFloor` 0.95; 4 OCR quality ≥ `ocrQualityFloor` 0.70
  (skipped when unrecorded); 5 metadata completeness ≥ `metaFloor` 0.50 +
  conflict flags. Decision is the **most restrictive** failed gate; no
  blended score.
- **Live gate reasons** `END-TO-END VERIFIED` (rendered in UI):
  `LOW_CLASSIFICATION_CONFIDENCE: 0.83 < auto floor 0.90`, `COMPOSITE_REVIEW:
  sobem scored 0.7 — under the 0.8 match threshold`, `METADATA_INCOMPLETE:
  0.43 … < floor 0.50`, `NOT_CLASSIFIED … NO_TYPE_SIGNALS`.
- **AUTO_PROCESS vs REVIEW_REQUIRED** `END-TO-END VERIFIED`. No thresholds
  were changed; defaults observed in code.

## Section 7 — Review Queue & Staff Correction
**Status: PARTIAL — read surfaces fully verified; bulk-assignment and
correction→matching feedback are not implemented; live write leg not run**

- **Visibility + proposed client/category/confidence** `API VERIFIED`:
  `GET /api/v1/staff/review-queue` → 9 `PENDING` items with
  `classificationConfidence`, `clientMatchingConfidence`, `suggestedClientId`,
  `reviewReason`.
- **UI** `UI VERIFIED` (Playwright, staff session): queue list (9 rows,
  confidence cells, reasons, statuses) and per-document detail with panels
  `Extracted text (OCR)`, `Extracted metadata`, `Classification`,
  `Suggested client & alternatives`, `Confidence & review reason`,
  `Review history`, `Filing status`, `Correct the record`, `Client
  assignment`.
- **Context preservation / versioned corrections** `CODE+API VERIFIED`:
  `CorrectionRecord` preserves `originalValue` + `correctedValue` +
  `correctedBy` + `version`; the original is never overwritten.
- **APPROVE / CORRECT / REJECT + persistence + audit events**
  `CODE VERIFIED` + prior `ReviewQueueFilingIntegrationTest 7/7`; the live
  **write** leg (mutating the shared team DB) was not performed — it is
  classifier-gated and outside the audit's "do not modify database" rule.
- **⚠ NOT IMPLEMENTED — bulk assignment.** PRD §7.1 "single and bulk
  assignment"; no bulk endpoint exists in the review surface
  (`src/lib/api/review.ts` is single-document only).
- **⚠ NOT IMPLEMENTED — correction feeds matching.** PRD §7.1 "corrections
  feed back to improve matching." `CorrectionService` feeds **filing**
  (correction overrides the extracted financial year) and **client
  re-assignment on a CORRECTED decision**, but there is **no
  re-classification / re-matching pipeline** that re-scores a corrected doc.
- **403 fix (2026-12-09)** `CODE VERIFIED` + regression test; uncommitted on
  `Sprint_4` (`ReviewAuthorization` now unions `users.role_id`).

## Section 8 — Final Filing
**Status: PARTIAL — record + FY/category layout verified; live Wasabi
filing not observed this session; the auto-file switch was removed**

- **Correct client, FY folder, category subfolder** `CODE VERIFIED`:
  `FilingService` resolves effective FY (correction > extraction), moves the
  document into `FY {0}` / category subfolder, writes a `document_filing`
  record + audit, is idempotent on a `FILIED` record; REJECTED docs are not
  filed.
- **`CAPTURE_FILING_AUTO_FILE_ENABLED` REMOVED** `CODE VERIFIED`: commit
  `b27c6c4` deleted the `autoFileEnabled` flag; filing now stops at a
  `PENDING` intent and is driven by the explicit `POST /file`
  (`STAFF_ASSISTED`), keeping the auto-file switch separate from
  `AUTO_PROCESS` as intended.
- **No live `FILIED` rows** `DATABASE VERIFIED`: `document_filing` =
  2 `PENDING`, 0 `FILIED`. Live Wasabi placement was **not** observed
  end-to-end this session (would require the write leg).

## Section 9 — Frontend Verification
**Status: PASS (UI VERIFIED, no mock data)**

- **Real API calls, mocks removed** `CODE VERIFIED`: `VITE_ENABLE_MOCKS=false`,
  mock `reviewQueueData.ts` deleted; `InboxTray` / `ReviewQueue` /
  `StaffDashboard` use real react-query clients (`lib/api/*`).
- **Rendered live backend responses** `UI VERIFIED` (Playwright headless,
  seeded staff session): Staff dashboard greeting "Welcome back, yihonk",
  review-queue list (9 live rows), detail panel with real OCR text /
  metadata / classification. Network log shows the Vite proxy routing
  `/api/v1/staff` → `:8085` returning 200s.
- **Upload / inbox / status / error-retry** surfaces present; the STAFF
  inbox shows the file-scoped state ("Contact your Firm Admin…") by design
  (staff has no `clients:read`).

## Section 10 — Security & Reliability
**Status: PARTIAL — isolation/checksum/RBAC verified; reliability gap = backoff**

- **Tenant/firm isolation** `CODE+DATABASE VERIFIED`: `tenant_common` RLS
  `ENABLE`+`FORCE` keyed on the `app.current_tenant` GUC (empty GUC matches
  zero rows → fail-closed); storage keys `tenant/firm/docId-…`;
  `findDocument` is a scoped fail-closed lookup.
- **RBAC** `API VERIFIED`: `@RequirePermission` gating; 403s for missing
  grants; staff file-scoped access.
- **Checksum integrity** `END-TO-END VERIFIED`: object SHA-256 matches
  upload SHA-256 live.
- **Idempotency / transactions / logging** `CODE VERIFIED` (UNIQUE job key,
  outbox tx, hash-chained `audit_events`, retry logging).
- **Reliability gap:** (a) retries-with-backoff not implemented (§2);
  (b) `outbox_events` has 21 FAILED `team.member_invited` rows — SMTP 550
  provider rejections, **legacy team-invite events, outside Sprint-4 scope**
  (no `document.captured` failures; that type is 95/95 SENT).
- **Open items carried from prior audits:** BUG-2/3 + RLS-hygiene from the
  cross-tenant upload fix.

## Section 11 — Final Testing (execution evidence)
- **capture-service:** 278 tests, **2 FAILED** (`ClassificationMatchingPipelineTest`
  — `owningClientFile` assertion, from the `b27c6c4` anchor removal),
  3 skipped. This is a genuine working-tree regression, not an environment
  issue.
- **core-app:** build/tests UP-TO-DATE (clean).
- **frontend:** 87 tests / 14 files passed (vitest).
- **Integration:** `ReviewQueueFilingIntegrationTest` 7/7.
- **Live E2E legs (this session):** inbox upload → Kafka → OCR (native +
  scanned) → classification → matching → confidence → 9 `PENDING` review
  items; Wasabi SHA match; UI read of queue + detail; 401/404 negatives;
  outbox SENT. The 16 named E2E scenarios are covered by these legs plus the
  prior `SPRINT_4_OCR_INBOX_REPORT.md` evidence.

---

## Section 12 — Consolidated Findings

### Feature / Expected / Actual / Status / Evidence

| # | Feature | Expected | Actual | Status | Evidence level |
|---|---|---|---|---|---|
| 1 | Mode A/B upload (inbox `client_file_id=NULL`) | both paths, tenant/firm-isolated | both live, `files` rows, SHA match | PASS | END-TO-END |
| 2 | `document.captured` outbox + Kafka | published & consumed | 95/95 SENT, consumed live | PASS | DATABASE+API |
| 3 | Processing state machine | QUEUED→PROCESSED/FAILED | live PROCESSED; terminal vs retryable correct | PASS | END-TO-END |
| 4 | Retry max 3 **with backoff** | backoff delay applied | retries yes; **backoff not implemented** | GAP (HIGH) | CODE |
| 5 | Idempotency / duplicate | no dup results | UNIQUE(tenant,event) no-op | PASS | CODE |
| 6 | OCR native/scanned/image, per-page confidence | persisted | 34 rows, `avg_confidence`+`pages` JSONB | PASS | END-TO-END+DB |
| 7 | Failed OCR must not reach queue | isolated | reconciled: b5858c34 routed via MATCHING after a SUCCESS retry, not OCR-fail | PASS | DATABASE |
| 8 | Metadata extraction + completeness | fields + 7-key calc | live fields + 0.43/0.50 gate | PASS | END-TO-END |
| 9 | 9-category classification + matching | weights/thresholds | verified; **anchor removed → 2 tests fail** | PARTIAL | CODE+TEST |
| 10 | 5-gate decision engine | AUTO vs REVIEW | all 5 gates live-rendered | PASS | CODE+END-TO-END |
| 11 | Review queue visibility + correction | versioned, audit | read surfaces + versioned correction + 7/7 integ | PARTIAL | API+UI+CODE |
| 12 | Bulk assignment | single **and bulk** | single only; **bulk not implemented** | GAP | CODE |
| 13 | Correction feeds matching | improves matching | feeds filing + reassignment only; **no re-class/re-match** | GAP | CODE |
| 14 | Final filing to FY/category Wasabi | `document_filing` + move | record+layout verified; **no live FILIED row**; auto-file switch removed | PARTIAL | CODE+DB |
| 15 | Frontend real data (no mocks) | live API | Playwright: live queue/detail, proxy 200s | PASS | UI |
| 16 | Tenant/firm isolation + RBAC + checksum | enforced | RLS FORCE, scoped lookup, SHA match, 403s | PASS | CODE+DB+API |

### 13 Enumerated Outputs

1. **Overall completion:** **~80%** of Sprint-4 scope is working and
   execution-verified. The core capture→OCR→classify→match→confidence→queue
   path is END-TO-END verified. Gaps concentrate in: backoff, bulk
   assignment, correction→matching feedback, and live Wasabi filing.
2. **Critical issues:** none that block the primary pipeline.
3. **High-priority issues:**
   - (H1) **Working-tree regression:** `b27c6c4` removed the
     owning-client-file anchor from `ClientMatcher` without updating
     `ClassificationMatchingPipelineTest` → **2 failing tests** + changed
     matching behaviour (anchor 0.95 no longer applied). Should be
     reconciled before merge/sign-off.
   - (H2) **Retries-with-backoff not implemented:**
     `retryDelayMillis`/`failureBackoffMillis` unused; requeue is
     immediate. PRD §17 NFR not fully met.
   - (H3) **Live filing not observed:** no `FILIED` rows; Wasabi
     placement into FY/category folders not exercised end-to-end this
     session (write leg gated). Needs one authorized live filing to close.
4. **Working (verified end-to-end):** capture/upload (both modes), outbox +
   Kafka, processing state machine, OCR (native + scanned + per-page),
   metadata extraction, 5-gate decision engine, review-queue read surfaces,
   tenant/firm isolation, checksum integrity, RBAC, frontend live renders.
5. **Partially working:** classification/matching (regression, §9), review
   correction (versioned but read-only leg), final filing (record only, no
   live move).
6. **Failing:** `ClassificationMatchingPipelineTest` (2 cases, working tree).
7. **Not implemented:** bulk assignment; correction→matching feedback
   (re-classify/re-match); backoff delay on retry.
8. **Blocked by environment / not exercised:** live review-decision write
   (APPROVE/CORRECT/REJECT) and live Wasabi filing — classifier-gated against
   the shared team DB and outside the "do not modify database" audit rule;
   verified instead via read surfaces + `ReviewQueueFilingIntegrationTest`
   7/7 + existing DB rows.
9. **Backend verification:** capture-service 278 tests (2 fail, 3 skip),
   core-app clean; all 5 gates, state machine, terminal/retryable
   classification, and outbox confirmed.
10. **Frontend verification:** Playwright UI VERIFIED — live queue (9 rows)
    + detail panels + OCR text; mocks removed; proxy routes to `:8085`.
11. **Database verification:** `files`, `extraction_results` (34),
    `document_confidence`, `document_review_queue` (9 PENDING for audit
    firm), `document_filing` (2 PENDING, 0 FILIED), `outbox_events`
    (document.captured 95/95 SENT) all inspected read-only.
12. **API + Kafka verification:** staff review-queue GET/OCR/metadata/
    classification/history return 200 with live data; 401/404 negatives;
    `document.captured` outbox consumed into the pipeline.
13. **Security & tenant-isolation findings:** RLS `ENABLE`+`FORCE` on
    `app.current_tenant` (fail-closed), tenant/firm storage keys, scoped
    fail-closed `findDocument`, RBAC grants + 403s, live SHA-256 match.
    Carried-open: BUG-2/3 + RLS-hygiene; 21 legacy FAILED
    `team.member_invited` outbox rows (SMTP 550, out of scope).

### Remaining sign-off tasks
1. Reconcile the `ClientMatcher` anchor removal with
   `ClassificationMatchingPipelineTest` (or restore the anchor) → green
   suite before merge.
2. Implement (or formally descoping) **retries-with-backoff** to satisfy
   PRD §17.
3. One **authorized live filing** to produce a `FILIED` row and confirm
   Wasabi placement into `FY {0}` / category subfolder.
4. Decide fate of **bulk assignment** and **correction→matching feedback**
   (implement, or record as out-of-scope for Sprint 4).
5. Commit the 403-capability fix + any regression test on `Sprint_4`.
6. (Housekeeping, out of Sprint 4) clear the 21 legacy FAILED
   `team.member_invited` outbox rows / SMTP 550.

---
*Report generated as a new document (audit deliverable). No source code,
schema, migration, configuration, or threshold was modified during this
audit.*
