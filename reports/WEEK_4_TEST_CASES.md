# WEEK 4 — Test Cases (independent QA, all 21 modules)

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

Every case below maps to a **real test** (backend JUnit / frontend vitest) that was executed —
not a mock. Where a case is a live-connectivity assertion, it is marked **[LIVE]** and listed
in `WEEK_4_CONNECTIVITY_REPORT.md` as a read-only runbook (not executed here, per the Phase 5
posture).

Legend: `B` = backend unit/integration, `F` = frontend vitest, `[LIVE]` = shared-Postgres/Wasabi
leg.

## 1–6 · Upload / inbox / capture / Kafka / pipeline / OCR

| # | Module | Case | Source |
|---|---|---|---|
| 1 | Upload | same-firm upload 201; cross-firm/cross-tenant → 403; ungranted → 403 | `core-app` ClientFileUploadDownloadTest |
| 1 | Upload | unknown clientFileId → 404 (BUG-2 currently 500) | [LIVE] connectivity |
| 2 | General inbox | inbox document appears in the firm's inbox with correct mime/size | `capture-service` DocumentCapturedConsumerTest |
| 3 | Client-file upload | a client-file-scoped upload lands under the right client file | `core-app` ClientFileIntegrationTest |
| 4 | Kafka producer | capture outbox → `document.captured` published (idempotent, dedup) | `capture-service` OcrCompletedPublisherTest / outbox tests |
| 4 | Kafka consumer | `document.captured` consumed → pipeline runs exactly-once; DLQ on malformed | `DocumentCapturedConsumerTest`, `MalformedPayloadDlqTest` |
| 5 | Pipeline | OCR → metadata → classification → confidence → review/enqueue full chain | `DocumentProcessingPipelineTest`, `OcrCompletedPipelineE2ETest` |
| 6 | OCR | a captured document is OCR-extracted and metadata is derived from the real text | `RealOcrPipelineTest` (env-gated: `OCR_PYTHON`+`OCR_TESSERACT`; self-skips otherwise — counted, not faked) |

## 7–12 · Metadata / classification / matching / confidence / review-queue / correction

| # | Module | Case | Source |
|---|---|---|---|
| 7 | Metadata extraction | each extractor (pdf/xlsx/docx/image) yields typed metadata + provenance | `MetadataExtractionPipelineTest`, extractor tests |
| 8 | Classification | one of the 9 PRD categories + 16 doc types assigned with confidence | `ClassificationMatchingPipelineTest` |
| 9 | Client matching | UNAMBIGUOUS auto-matches; AMBIGUOUS carries all candidates + reasons | `ClassificationMatchingConsumerTest`, matching tests |
| 10 | Confidence engine | two **separate** confidences (classification vs matching) + overall gate; low-confidence → REVIEW_REQUIRED reason tag | `ConfidenceEvaluationPipelineTest`, `ConfidenceConsumerTest` |
| 11 | Review queue | paged + filterable worklist; detail + confidence snapshot; claim PENDING→IN_REVIEW; decision final (409 on re-decide); CORRECTED needs ≥1 field (400 otherwise) | `ReviewQueueServiceTest` (B) + `ReviewQueue.test.tsx` list tests (F) |
| 12 | Metadata correction | versioned, original-preserving; known-field vocabulary (invented → 400); idempotent no-op on unchanged; effective value = latest correction | `CorrectionServiceTest` (B) + `ReviewQueue.test.tsx` M1/M3 (F) |

## 13–18 · Approval / auto-filing / folder templating / final placement / provenance / audit

| # | Module | Case | Source |
|---|---|---|---|
| 13 | Approval | idempotent approve; reject + reason; rejected docs never file; unresolved client not approvable for filing | `ReviewQueueServiceTest` + `ReviewQueueFilingIntegrationTest` |
| 14 | Auto filing | auto-file ON → approval places in the same call; OFF → PENDING intent, placement waits; a second doc into the same destination **reuses** folders | `ReviewQueueFilingIntegrationTest`, `FilingServiceIntegrationTest` |
| 15 | Folder templating | client-file root → `FY {year}` → PRD category subfolder; unique-path index, no duplicate; manual + template coexist | `FilingServiceIntegrationTest` |
| 16 | Final placement | `files.folder_id` moves to the leaf folder; a 0-row move = FAILED (no false success) | `FilingServiceIntegrationTest` |
| 17 | Provenance | filing record stores original name/storage-key, doc/client/tenant/firm ids, final folder, capture+filing timestamps, method, approver+filer | `FilingServiceIntegrationTest` |
| 18 | Audit | hash-chained review/filing trail (actor, action, chainSeq, eventHash); correction rows sealed | `ReviewAuditRecorder` assertions in review/filing tests |

## 19–21 · Error/retry + security + E2E scenarios A–F

| # | Module | Case | Source |
|---|---|---|---|
| 19 | Error / retry | filing FAILED/EXCEPTION is retryable (attempts++, last_error cleared on success); transient-storage drain/retry | `TransientStorageRetryDrainTest`, `DrainRunnerIntegrationTest` |
| 19 | Error / retry | storage/DB failure → record lands FAILED, decision stands, safe retry | `FilingServiceIntegrationTest` |
| 20 | Security | tenant+firm scoping on every read/write; RLS as second layer; unauthorized folder → FAILED; cross-firm placement impossible | `FilingServiceIntegrationTest` grant cases + core-app cross-tenant tests |
| 21 | E2E A–F | **A** clean high-confidence auto-route; **B** low-confidence → review → correct → approve → file; **C** ambiguous client → staff picks → corrected filing; **D** rejected → never files; **E** undeterminable destination (no FY/client) → EXCEPTION, approval stands; **F** transient failure → retry to FILIED | Composite of `OcrCompletedPipelineE2ETest` + `FilingServiceIntegrationTest` + `ReviewQueueFilingIntegrationTest` |

## Frontend screens (all 87 vitest tests, `clients/web`)

Review-queue list (5) + detail (6) + Phase-6 panels (5) = 16 in `ReviewQueue.test.tsx`;
Staff Dashboard, Staff Client Detail, Firm Dashboard, Firm Recycle Bin, Files/Share/Preview
pages, auth store/redirect, and `authClient`/`clients` API tests make up the remaining 71.
`tsc --noEmit` clean; `npm run build` (production) succeeds.
