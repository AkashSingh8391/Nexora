# PHASE 4 — Test Execution Report

**Run:** 2026-12-08 (IST), branch `Sprint_4`. Environment: local Kafka broker (`haawks-p1-kafka`, :9094), shared PostgreSQL `haawks` DB (read-only probes via `phase4-psql.sh`; writes only pipeline-owned rows for this tenant's own documents), Wasabi storage, core-app :8080.

## 1. Unit / integration (Gradle)

```
./gradlew :services:capture-service:test
BUILD SUCCESSFUL — 121 tests, 0 failures, 0 errors, 0 skipped
```

Per relevant suite (from `build/test-results/test/*.xml`):

| Suite | Tests | F | E |
|---|---|---|---|
| classification.DocumentTypeClassifierTest | 19 | 0 | 0 |
| matching.ClientMatcherTest | 19 | 0 | 0 |
| confidence.ConfidenceEvaluatorTest | 14 | 0 | 0 |
| ClassificationMatchingConsumerTest | 4 | 0 | 0 |
| ClassificationMatchingPipelineTest | 12 | 0 | 0 |
| ConfidenceConsumerTest | 4 | 0 | 0 |
| ConfidenceEvaluationPipelineTest | 9 | 0 | 0 |
| OcrCompletedPipelineE2ETest | 3 | 0 | 0 |
| MetadataExtractionPipelineTest | 7 | 0 | 0 |
| review.ReviewQueueServiceTest | 20 | 0 | 0 |
| web.ReviewStaffApiTest | 10 | 0 | 0 |

All other suites in the module are green in the same run. No code changes in Phase 4; these confirm the audited services still pass.

## 2. Live E2E — 16 sample documents through the real pipeline

Uploads: 15 via `POST /api/v1/inbox/upload`, 1 (`match14_ambiguous`) via `POST /api/v1/client-files/bcffc156-…/upload` (viyam's "Default File"), owner token. Every upload returned 201 + documentId.

**All 16 documents** ended with `extraction_results` + `document_classification` + `document_confidence` rows. Extraction methods: 15× `NATIVE_PDF`, 1× `TESSERACT` (the PNG image — proving the OCR-image path, not just PDFs).

| Fixture | Classification (live) | Match (live) | Decision (live) | Review queue |
|---|---|---|---|---|
| cat1_identity | PASSPORT / IDENTITY_AML @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat2_engagement | ENGAGEMENT_LETTER / ENGAGEMENT_LETTERS @0.83 | MATCHED viyam @1.00 | **REVIEW_REQUIRED** | PENDING — "LOW_CLASSIFICATION_CONFIDENCE: 0.83 < auto floor 0.90" |
| cat3_invoice | INVOICE / SOURCE_FINANCIAL_RECORDS @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat4_vat | VAT_RETURN / COMPLIANCE_OUTPUTS @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat5_filing | FILING_CONFIRMATION / FILING_EVIDENCE @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat6_approval | SIGNED_APPROVAL / CLIENT_APPROVALS_SIGNATURES @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat7_recon | RECONCILIATION / WORKING_PAPERS @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat8_advisory | ADVISORY_LETTER / ADVICE_CORRESPONDENCE @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| cat9_policy | FIRM_POLICY / INTERNAL_FIRM_RECORDS @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |
| match10_exact | BANK_STATEMENT / SOURCE_FINANCIAL_RECORDS @1.00 | MATCHED AUDIT Main 034115 @1.00 | AUTO_PROCESS | — |
| match11_composite | PAYROLL / SOURCE_FINANCIAL_RECORDS @1.00 | MATCHED AUDIT Main 034115 @1.00 | AUTO_PROCESS | — |
| match12_unknown | INVOICE / SOURCE_FINANCIAL_RECORDS @1.00 | **UNMATCHED** @0.00 | UNMATCHED | PENDING — "NO_MATCH: no candidate reached the 0.5 review floor… NO_CLIENT_MATCH" |
| match13_variation | VAT_RETURN / COMPLIANCE_OUTPUTS @1.00 | REVIEW_REQUIRED @0.70 (suggested `sobem`) | REVIEW_REQUIRED | PENDING — "COMPOSITE_REVIEW: sobem scored 0.7 — under the 0.8 match threshold; a human confirms" + "METADATA_INCOMPLETE: 0.43 of key fields present < floor 0.50" |
| match14_ambiguous | TAX_COMPUTATION / COMPLIANCE_OUTPUTS @1.00 | **AMBIGUOUS** @0.00, `matched_client_id` NULL | AMBIGUOUS | PENDING — "MULTIPLE_CLIENT_MATCHES: 2 viable candidates — no arbitrary pick; a reviewer selects" |
| match15_conflicting | SELF_CERTIFICATION / IDENTITY_AML @0.71 | MATCHED sobem @1.00 | **REVIEW_REQUIRED** | PENDING — "LOW_CLASSIFICATION_CONFIDENCE: 0.71 < auto floor 0.90 · CONFLICTING_EXTRACTED_DATA: MULTIPLE_COMPANY_NAMES, MULTIPLE_DATES · METADATA_INCOMPLETE 0.43 < 0.50" |
| cat16_tesseract_email | EMAIL_CORRESPONDENCE / ADVICE_CORRESPONDENCE @1.00 | MATCHED viyam @1.00 | AUTO_PROCESS | — |

**Decision tally: 11 AUTO_PROCESS / 3 REVIEW_REQUIRED / 1 UNMATCHED / 1 AMBIGUOUS** (16 total) — no document was auto-filed, auto-created, or cross-assigned against the brief's safety rules. All five non-AUTO documents are in `document_review_queue` (status PENDING), each with a human-readable multi-gate reason and, where a candidate existed, a `suggested_client_id` for the reviewer.

## 3. Safety & isolation checks (live, read-only probes)

- **Never auto-create:** after `match12` (unknown client `Zetawave Systems Ltd`), `SELECT count(*) FROM tenant_common.clients WHERE name ILIKE '%zetawave%'` → **0**. The pipeline wrote zero rows to `clients` across all 16 documents.
- **No cross-firm / cross-tenant assignment:** every non-null `matched_client_id` from the 16 classification rows joins back to tenant `b8daa2b1-f01a-4ae8-8a8e-add86152d56e` / firm `511d555c-3360-4a1b-ab1e-1cb69bb1a177` — the same tenant/firm that owns every uploaded document. Notably, the DB contains a **homonymous `viyam` client in a different tenant** (`60ef2cc2-…` / `32edd4c6-…`); the ten fixtures naming "viyam" all matched the same-tenant `viyam` (`a4372ea5-…`) and never the cross-tenant one.
- **Fail-closed:** `match14` (owning file `viyam` + exact name of another client) → AMBIGUOUS with no assignment; `match12` → UNMATCHED with no assignment. Both parked in the review queue rather than guessed.
- **Mandatory review not bypassed:** every decision below the 0.90/0.95 floors or with terminal matching status produced a review-queue row; none of the 5 was auto-resolved.
- **Audit:** `tenant_common.audit_events` contains `document_review.enqueued` ×5 for exactly those five documents, hash-chained (`event_hash`/`previous_hash`/`chain_seq`), plus `document.uploaded` and `document.captured` entries.
- **Persistence:** confidence decisions persisted in `document_confidence` with separate `classification_confidence` and `matching_confidence` columns (e.g. match13: 1.00 / 0.70 — the two scales are stored independently, as required).
- **Kafka contract reuse:** the run observed no new topics; the existing `haawks.documents.captured`, `haawks.documents.ocr-completed`, `haawks.documents.classified` chain (consumer groups `capture-service`, `capture-classification`, `capture-confidence`) carried all 16 documents. Outbox carried `document.captured` events with `tenantId`/`firmId`/`sha256`/`eventId` payload (verified for cat1 & cat16 — the sha256s differ per nonce, confirming dedupe-by-content works as documented).

## 4. Incidents during execution (both root-caused, both resolved; see Implementation Report §4)

1. 13/16 stalled at "PROCESSED with no extraction row" after an OCR-off consumer had advanced offsets → re-driven with nonce-fresh bytes.
2. 6/16 stalled the same way when a `@SpringBootTest` run joined the live `capture-service` consumer group → re-driven with nonce-fresh bytes after confirming a clean single-consumer group.

Both are test-environment hygiene issues, not product defects; the service's `(tenant, eventId)` + sha256 dedup behaved as designed.

## 5. PASS criteria check (from the brief)

| Criterion | Status |
|---|---|
| All nine categories tested | ✅ live table §2 (all 9 categories appear) |
| Client matching against actual firm clients | ✅ 10 fixtures matched 3 real clients (`viyam`, `AUDIT Main 034115`, `sobem`) |
| Ambiguous & unknown handled safely | ✅ AMBIGUOUS/UNMATCHED terminal → review queue, no assignment, no creation |
| Confidence decisions persisted | ✅ 16/16 `document_confidence` rows with separate class/match scores |
| Review Queue handoff verified | ✅ 5/5 non-AUTO rows PENDING with reasons; `ReviewStaffApiTest` covers the HTTP decision path |
| Tenant & firm isolation verified | ✅ §3 join-back + cross-tenant homonym negative |
| No OCR / metadata-extraction reimplementation; no Review Queue UI / Automatic Filing / Search Indexing; lifecycle statuses unchanged; unrelated modules untouched | ✅ zero production-code changes in this phase |

**Overall: PASS.** Open items (registration-number / client-reference live coverage, etc.) are tracked in `PHASE_4_TODO.md`.
