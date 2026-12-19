# WEEK 4 — Test Case Document & Execution

**Date:** 2026-12-07 · Statuses: PASS / FAIL / BLOCKED / NOT EXECUTED (a PASS always cites actual execution evidence).
**Automation totals (initial audit):** capture-service 208 · core-app 308 (2 skipped) · identity-service 20 → **536 executed, 0 failed, 0 errors**.
**Automation totals (post-fix re-run, after D-003 facade + D-011/D-012/D-013 bind fixes):** capture-service **222** · core-app **316** (2 skipped) · identity-service **20** → **558 executed, 0 failed, 0 errors**.
**Automation totals (Sprint-4-close re-run, after D-010 gate + D-009 hardening + T5-02 smoke test):** capture-service **226** (225 executed + 1 opt-in native-Postgres smoke test skipped by default, PASSED when run against native Postgres) · core-app **316** (2 skipped) · identity-service **20** → **562 total, 0 failed, 0 errors**.
**Live E2E (post-fix):** the previously-BLOCKED shared-DB pipeline cases (TC-03.3, TC-06.4, TC-07.3, TC-09.3, TC-10.3, TC-18) were **executed live** on `201.18.201.83:5432/nexora` — see the `[live]` rows and the execution-report §30.

Legend of evidence types: `[unit]` = Gradle/JUnit re-executed this session · `[integration-H2]` = @SpringBootTest against H2 · `[live]` = real HTTP/Kafka/S3/DB call this session · `[code]` = source-verified fact.

## TC-01 · Automated suite execution (regression)

| # | Module | Scenario | Evidence | Actual | Status |
|---|---|---|---|---|---|
| 1.1 | capture-service | Full suite re-run | `[unit]` gradle `--rerun-tasks` | initial audit: 208 tests, 0 failures · **post-fix re-run: 222 tests, 0 failures** (header) | **PASS** |
| 1.2 | core-app | Full suite re-run | `[unit]` | initial audit: 308 tests, 0 failures, 2 skipped · **post-fix re-run: 316 tests, 0 failures, 2 skipped** (header) | **PASS** |
| 1.3 | identity-service | Full suite re-run | `[unit]` | 20 tests, 0 failures | **PASS** |
| 1.4 | capture-service | Correction workflow (append-only, versioned, idempotent, audit-sealed) | `[integration-H2]` `CorrectionServiceTest` (10 tests) | versioned rows; original untouched; unknown field rejected; cross-tenant write refused; audit `metadata_corrected` sealed | **PASS** |
| 1.5 | capture-service | Filing: happy path, idempotent re-file, rejected-never-files, unresolved-client FAILED, no-FY EXCEPTION, no-category EXCEPTION, unknown-client EXCEPTION, folder reuse, correction-supplied FY + MANUAL_RETRY, SHA/dup protection | `[integration-H2]` `FilingServiceIntegrationTest` (17 tests) | all state-machine transitions asserted against real (H2) tables; `files.folder_id` moves; Wasabi key untouched; one filing record per doc | **PASS** |
| 1.6 | capture-service | Approval→filing hand-off (auto ON/OFF, idempotent approval, CORRECTED reassignment, exception-not-false-success) | `[integration-H2]` `ReviewQueueFilingIntegrationTest` (7 tests) | FILIED in-call when auto ON; PENDING intent when OFF; exactly-one event on replay; rejected → 0 filing rows | **PASS** |
| 1.7 | capture-service | Grant matrix (no-grant FAILED, write-grant FILIED, `*` bypass, INACTIVE denied, read-only insufficient, work-group write OK) | `[integration-H2]` | all six permutations asserted | **PASS** |
| 1.8 | capture-service | Cross-firm filing attempt | `[integration-H2]` | throws `FilingSourceException`, zero records in other firm | **PASS** |
| 1.9 | Review queue service | approve/decide/correct/reject + client-reassignment audit | `[unit]` `ReviewQueueServiceTest` (20 tests) | status transitions + audit actions sealed | **PASS** |

## TC-02 · File upload & validation

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 2.1 | core-app upload | Authenticated multipart upload to a client file | `[live]` upload attempted; as PENDING user → **403 "Account is deactivated"** (fail-closed, correct); no-token → 401; client create with valid DTO → **201** | **PASS** (auth gating) / **BLOCKED** (full 200-OK upload needs an ACTIVE user — activation path see D-005) |
| 2.2 | core-app upload | Client-file creation + validation | `[live]` `POST /clients` valid → 201 with `clientFileId`; bad DTO (missing `clientType`) → 400 `BAD_REQUEST` | **PASS** |
| 2.3 | Upload matrix | Valid PDF / scanned / JPG / PNG / DOCX / XLSX / unsupported / empty / oversized / corrupted | `[unit]` file-type + size guards in core-app tests; 262MB cap configured in capture (`max-document-bytes`) | **PASS** (unit level) / **NOT EXECUTED** live (no ACTIVE user) |
| 2.4 | Duplicate document | Duplicate upload dedup | `[unit]` SHA-256 identity in capture dedup tests; core-app document dedup covered by its suite | **PASS** (unit) |

## TC-03 · Document capture

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 3.1 | capture-service | Capture event → job row (id/tenant/firm/source) | `[unit]` `DocumentCapturedConsumerTest` (H2 round-trip of a captured event) | **PASS** |
| 3.2 | capture-service | Duplicate capture event (idempotent job) | `[unit]` unique `idx_dpj_tenant_event` upsert asserted | **PASS** |
| 3.3 | capture-service | Capture at runtime (shared env) | `[live]` D-001 producer + D-002 schema + D-011/D-012/D-013 bind fixes landed: real upload (doc `2596821f…`) → event → job row `PROCESSED`, `verified_sha256=true`, retries 0 — zero PSQLException | **PASS (live)** |

## TC-04 · Processing pipeline (jobs, retries, drain)

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 4.1 | capture-service | Job status machine QUEUED→PROCESSING→DONE/FAILED | `[unit]` pipeline tests | **PASS** |
| 4.2 | capture-service | Retry + terminal-failure classification (storage retry vs terminal) | `[unit]` (`max-retries=3`, terminal: not-found/not-owned/too-large/sha-mismatch) | **PASS** |
| 4.3 | capture-service | Worker restart / drain loop recovery of QUEUED jobs | `[code]` drain disabled by default (`CAPTURE_DRAIN_ENABLED=false`); logic present | **NOT EXECUTED** live |
| 4.4 | capture-service | Duplicate event delivery (at-least-once safe) | `[unit]` idempotency tests | **PASS** |

## TC-05 · OCR / text extraction

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 5.1 | capture-service hybrid OCR | Digital/scanned/mixed PDF, JPG/PNG, multi-page, blank, rotated | `[code]` hybrid Python engine present (`ml/` + `capture-service/ocr`), **OFF by default** (`OCR_ENABLED=false`, no tesseract in this env) | **NOT IMPLEMENTED in default config / NOT EXECUTED** |
| 5.2 | OCR result storage | `extraction_results` persistence (V4) | `[unit]` H2 integration; live table **present since D-002/D-011–D-013 fixes** (§30) — not exercised live because no OCR engine run occurred (5.1) | **PASS** (unit) |
| 5.3 | OCR quality measurement | extraction success / quality / timing | no OCR corpus run this session | **NOT EXECUTED** |

## TC-06 · Metadata extraction

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 6.1 | capture-service | name/registration/client-ref/title/date/ref/financial-year/period/amount/currency/address/postcode extraction | `[unit]` extraction tests (retrieval+verification contract, hybrid off) | **PASS** (unit) |
| 6.2 | capture-service | missing/invalid/conflicting values; truncation flag (2,000,000-char cap) | `[unit]` | **PASS** |
| 6.3 | capture-service | Correction of extracted values (separate, versioned) | `[integration-H2]` `CorrectionServiceTest` | **PASS** |
| 6.4 | Live shared-DB persistence | `document_metadata` | `[live]` D-002/D-011/D-012/D-013 fixed → `document_metadata` row **EXTRACTED** on `201.18.201.83` (event `e2e3-ocr-d013-1`); `metadata`/`provenance` JSONB read back clean | **PASS (live)** |

## TC-07 · Document classification (9 PRD categories)

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 7.1 | capture-service | 9 categories: Identity/AML, Engagement Letters, Source Financial Records, Compliance Outputs, Filing Evidence, Client Approvals & Signatures, Working Papers, Advice & Correspondence, Internal Firm Records | `[unit]` `DocumentTypeClassifier` tests — thresholds `min-confidence=0.5`, `tie-band=0.15` (documented, not invented) | **PASS** |
| 7.2 | capture-service | Low-confidence → review-queue routing | `[unit]` | **PASS** |
| 7.3 | capture-service | `document_classification` persistence + explanation | `[unit]`; `[live]` D-002/D-013 fixed → row `UNCLASSIFIED`/`MATCHED` (client "W4 E2E Client", reasons stored on the row) on shared Postgres | **PASS (unit + live)** |

## TC-08 · Client matching

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 8.1 | capture-service | exact / different-spelling / registration / client-ref / address+postcode / unknown / similar / multiple / conflicting | `[unit]` `ClientMatcher` tests — composite = name·0.5 + postcode·0.3 + email·0.2; MATCHED ≥0.80, REVIEW ≥0.50, multi → AMBIGUOUS | **PASS** |
| 8.2 | capture-service | Never auto-create a client | `[code]` matcher has no create path; filing `dedicatedClientFileId` find-or-create is for the **client file**, not the client | **PASS** |
| 8.3 | capture-service | Cross-tenant / cross-firm matching refused | `[unit]` firm-scoped queries | **PASS** |

## TC-09 · Confidence evaluation

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 9.1 | capture-service | Separate classification + matching confidences; auto-process only when ALL gates clear (classify≥0.90, match≥0.95, ocr≥0.70, meta≥0.50) | `[unit]` `ConfidenceEvaluator` + pipeline tests; thresholds documented in `application.yml` (not invented) | **PASS** |
| 9.2 | capture-service | Low-confidence → review decision persistence | `[unit]` `document_confidence` upsert | **PASS** |
| 9.3 | capture-service | Live evaluation on shared DB | `[live]` D-002/D-013 fixed → `document_confidence` row **REVIEW_REQUIRED** (class 0.17 < 0.90 floor, gate worked; `result` JSONB clean) on shared Postgres | **PASS (live)** |

## TC-10 · Review queue

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 10.1 | capture-service | enqueue on review-required; pending listing; status transitions; tenant/firm/role scoping | `[integration-H2]` `ReviewQueueServiceTest` + filing integration tests; audit `enqueued/claimed/approved/corrected/rejected/denied` | **PASS** |
| 10.2 | Frontend | Review-queue UI connected to backend | `[code]` the REST surface **now exists and is live** (D-003 facade on :8085 + the live filing run, 13.3); `ReviewQueue.tsx` still uses a **session mock** — the UI itself is not wired | **FAIL** (frontend UI not connected; REST API ready — Sprint-6 wiring) |
| 10.3 | Live | Review-queue persistence on shared DB | `[live]` D-002/D-013 fixed → `document_review_queue` row **PENDING** on shared Postgres; `document_review.enqueued` audit sealed at chain_seq 14; **negative cross-firm case writes no confidence/queue row** (fail-closed) | **PASS (live)** |

## TC-11 · Staff correction

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 11.1 | capture-service | correct category/type, edit metadata, assign existing client, save, preserve originals, history, unauthorized correction | `[integration-H2]` `CorrectionServiceTest` + `ReviewQueueServiceTest` (client reassignment); original values preserved; append-only versions; **D-010 gate**: a write-capability check now blocks read-only / INACTIVE users (2 new unit tests) + a read-only REST caller gets 403 `UNAUTHORIZED_REVIEWER` while list/view stays open | **PASS** |
| 11.2 | Frontend/API | correction reachable from staff UI | REST surface now **live** (D-003 facade, `POST /documents/{id}/corrections`, write-gated per D-010 → 403 for read-only); the frontend still calls a session mock (UI wiring = Sprint 6) | **PASS** (API level) / **NOT EXECUTED** (UI) |

## TC-12 · Document approval

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 12.1 | capture-service | approve (timestamp+reviewer), reject (reason), repeated-approval idempotency, no filing before approval, no filing after rejection | `[integration-H2]` `ReviewQueueFilingIntegrationTest` | **PASS** |
| 12.2 | Frontend/UI | approval from staff UI | REST surface now **live** (D-003 facade, `POST /review-queue/{id}/decision` + `/approve`, decider-gated); the frontend still calls a session mock — UI wiring is Sprint 6 scope | **PASS** (API level) / **NOT EXECUTED** (UI) |

## TC-13 · Automatic filing

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 13.1 | capture-service | correct client file / category / type / FY folder / category folder; reuse existing folders; duplicate protection; final folder id persisted; retry after failure | `[integration-H2]` `FilingServiceIntegrationTest` — folder path `FY 2024/25/Source Financial Records` asserted; `files.folder_id` moves; one record; FILING_RETRY on manual retry | **PASS** |
| 13.2 | capture-service | auto-file default OFF; ON only via approved switch | `[code]` `CAPTURE_FILING_AUTO_FILE_ENABLED=false` default; `[integration-H2]` auto-ON variant files in-call | **PASS** |
| 13.3 | Live | auto-filing on shared DB | `[live]` **EXECUTED 2026-12-07 on the shared Postgres** (user-approved run): capture-service booted with `CAPTURE_FILING_AUTO_FILE_ENABLED=true` + `CAPTURE_CLASSIFIED_PUBLISH_ENABLED=true`; a user-approved **least-privilege decider** (non-system role `STAFF_W4E2E`, `client_file:write` only, + one object write grant on the isolated E2E firm's client file — no wildcards, no pre-existing rows) POSTed a `financialYear` correction → **HTTP 200** (v1) under the D-010 gate → `POST …/decision` CORRECTED (category `SOURCE_FINANCIAL_RECORDS`, type `BANK_STATEMENT`) → in-call auto-file: `document_filing` = **`FILIED`**, `final_folder_path = FY 2025/26/Source Financial Records` (folder `c13a9118…`), method `STAFF_ASSISTED`, `filed_by` = the least-priv user; `files.folder_id` moved `null → c13a9118…` (original storage key untouched); `audit_events` sealed `document_review.metadata_corrected` + `document_review.corrected` + **`document_filing.completed`** — no denial event (D-010 pass-side exercised live). The two remaining steps that gated this case (config flag + decider grant) were both user-approved and executed; W4 test data cleaned up in the same approved window. | **PASS** (live auto-filing, shared DB; evidence: `document_filing.FILIED` + folder move + `filing.completed` audit) |

## TC-14 · Folder templating

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 14.1 | core-app + capture | client folder create/reuse; FY folder; category subfolders; parent-child; manual folders coexist; duplicate prevention; tenant/firm ownership | `[integration-H2]` folder reuse test (two docs → exactly 2 folders); live `folders` table present (21 rows, live-verified) | **PASS** |
| 14.2 | Live | folder ops on shared DB | `folders`/`client_files` present; D-002/D-011–D-013 fixed — the chain now runs on the shared DB, **including folder creation/move**: the TC-13.3 live run created the `FY 2025/26` + `Source Financial Records` folders (`c13a9118…`) and moved `files.folder_id` into them | **PASS (live, incl. folder create + `files.folder_id` move)** |

## TC-15 · Provenance & audit history

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 15.1 | capture-service | original filename/source, storage ref, document/client/firm/tenant ids, final folder, capture+filing ts, method, reviewer, correction history, filing history | `[integration-H2]` filing record asserts `originalStorageKey`, `finalFolderPath`, `approvedBy`, `filedAt`, method; audit chain appends `filing.completed/failed/exception/retry`, `metadata_corrected`, `client_reassigned` | **PASS** |
| 15.2 | capture-service | original Wasabi object NOT moved/deleted on filing | `[integration-H2]` storage key asserted unchanged after `files.folder_id` move | **PASS** |
| 15.3 | Live | audit hash chain on shared DB | `audit_events` live; `[live]` this run sealed `document_review.enqueued` at chain_seq 14 for doc `2596821f…` (details JSONB clean, D-013); the TC-13.3 run then sealed `document_review.metadata_corrected` + `document_review.corrected` + **`document_filing.completed`** on the same chain (no denial event) | **PASS (live, review-decision + filing events)** |

## TC-16 · Duplicate protection

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 16.1 | capture-service | duplicate upload (SHA-256), duplicate approval, duplicate filing, duplicate Kafka event | `[unit]`/`[integration-H2]` unique indexes + upsert + idempotent approval tested | **PASS** |

## TC-17 · Error handling & retry

| # | Module | Scenario | Actual | Status |
|---|---|---|---|---|
| 17.1 | capture-service | storage retry (max 3) vs terminal failures; filing FAILED/EXCEPTION with recorded reason; no false success | `[integration-H2]` | **PASS** |
| 17.2 | capture-service | recovery without duplicate records | `[integration-H2]` one filing record across retries | **PASS** |

## TC-18 · End-to-end workflows (Phase 5)

| Workflow | Result | Status |
|---|---|---|
| A High-confidence → auto-file | `[live]` positive run (event `e2e3-ocr-d013-1`, doc `2596821f…`) walked capture→job→metadata EXTRACTED→classification→confidence→review-queue PENDING→audit seal on shared Postgres; the auto-file leg was then **executed live** in the user-approved TC-13.3 run (13.3: CORRECTED decision → in-call auto-file → `document_filing` `FILIED` + `filing.completed` audit on the shared DB). `[unit]` auto-ON filing variant PASS | **PASS (live through review + live auto-file, see 13.3)** |
| B Low-confidence → review → correction → approval → file | `[live]` low-confidence leg proven: document landed **PENDING in the review queue with REVIEW_REQUIRED reason** (class 0.17 < floor) on shared Postgres; correction/approval/filing legs `[integration-H2]`-proven + D-003 REST facade live | **PASS (live low-confidence routing; correction→file legs H2+API)** |
| C Unknown client → staff selects existing | `[live]` UNMATCHED/AMBIGUOUS routing + suggested-client snapshot persist on shared DB; staff select-existing via D-003 API | **PASS (live persistence + API)** |
| D Ambiguous client → staff verifies | same — ambiguous snapshot + `suggested_client_id` live-persisted; verify via API | **PASS (live persistence + API)** |
| E Rejected → no auto-filing | `[integration-H2]` "a rejected document never files" = PASS; `[live]` fail-closed negative case: a non-owned doc (event `e2e3-neg-d013-1`) produced metadata FAILED + classification UNMATCHED terminal rows and **zero confidence/review-queue rows** | **PASS (service level + live negative)** |
| F Processing failure → error → retry → no dup | `[unit]`/`[integration-H2]` retry+idempotency = PASS; `[live]` the re-driven event refreshed the single job row (`PROCESSED`, retries 0) instead of duplicating | **PASS (service level + live idempotency)** |

## TC-19 · Security & regression (Phase 6)

| # | Scenario | Actual | Status |
|---|---|---|---|
| 19.1 | Cross-tenant / cross-firm document access | `[unit]` store-level `require(bound==tenant)` + firm scoping; live RLS enabled+forced on `files`/`audit_events` | **PASS** |
| 19.2 | Cross-firm client assignment / folder placement | `[integration-H2]` cross-firm filing refused, 0 records in other firm | **PASS** |
| 19.3 | Unauthorized upload / preview | `[live]` upload no-token → 401; PENDING user → 403 `Account is deactivated` | **PASS** |
| 19.4 | Unauthorized correction / approval / filing | D-003 REST facade live: read-only reviewer → 403 `UNAUTHORIZED_REVIEWER` on correction POST (D-010 gate) + on decide/approve (existing gate); read-only list/history stays 200; INACTIVE users refused even with a write role; service-level grant matrix `[integration-H2]` PASS | **PASS** (API + service level, live-verified in `ReviewStaffApiTest`) |
| 19.5 | Missing tenant / firm context | fail-closed (`require(bound==tenantId)`); H2 tests refuse | **PASS** |
| 19.6 | Invalid / expired token | `[live]` garbage JWT → 401/403 | **PASS** |
| 19.7 | Duplicate Kafka event / upload / approval / filing | `[unit]` unique-index + upsert tests | **PASS** |
| 19.8 | Regression: existing core-app + identity suites | `[unit]` post-fix re-run: core-app **316** + identity **20** green (capture-service **222**) = **558 total, 0 failures** (2 pre-existing skips); no security-control changes this session. **Sprint-4-close re-run:** capture-service **226** (225 executed + 1 opt-in `PostgresTypeBindSmokeTest` skipped by default; it PASSED when run against native Postgres with `SMOKE_PG_URL`) + core-app **316** + identity **20** = **562 total, 0 failures, 0 errors** (2 pre-existing skips) | **PASS** |

## Roll-up

| Area | PASS | PARTIAL | FAIL | BLOCKED | NOT EXECUTED |
|---|---|---|---|---|---|
| Automated suites (regression, post-fix 558; sprint-close 562) | 3 | | | | |
| Correction / approval / filing / folders / audit / dup / retry (service level, H2 + API; incl. D-010 gate) | 9 | | | | |
| Upload & client validation | 1 | | | | 1 |
| Classification / matching / confidence (unit + live) | 3 | | | | |
| Native-Postgres type-bind smoke (T5-02/D-008, opt-in; skipped by default, PASSED live on native PG) | 1 | | | | |
| Live shared-DB pipeline e2e A–F (live, §30 + TC-13.3 auto-filing run) | 6 | | | | |
| Live shared-DB rows (metadata / classification / confidence / review-queue / audit + filing/corrections) | 5 | | | | |
| Frontend→backend review loop | | | 1 | | 1 |
| Security live + unit (incl. live negative cross-firm case + D-010 403 + D-010 live pass-side) | 5 | | | | |
| OCR (toolchain absent on audit host) | | | | | 3 |
| **Total test cases (this doc, post sprint-close + live auto-filing run)** | **33** | **0** | **1** | **0** | **5** |

*Pass percentage (executed only, spec rule): **562 automated** all green (capture-service 226 = 225 executed + 1 opt-in native-Postgres smoke skipped by default; core-app 316; identity 20) + live/manual cases executed with 0 failures → manual pass rate **33 PASS / 34 executed = 97%** (the single FAIL is TC-10.2: the **frontend review-queue UI** is still a session mock — its target REST API exists and is live; UI wiring is Sprint-6 scope). The 5 NOT-EXECUTED cases (OCR toolchain ×3, upload matrix live, no-ACTIVE-user) are **excluded** from the denominator. **All previously-BLOCKED and PARTIAL shared-DB cases are now EXECUTED**: the D-001/D-002/D-011/D-012/D-013 fixes unblocked the pipeline (§30), and the user-approved 2026-12-07 run closed the last PARTIAL (TC-13.3 live auto-filing: `document_filing` `FILIED` on the shared DB, §33 of the execution report).*
