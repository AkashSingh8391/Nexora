# PHASE 4 — Classification, Client Matching & Confidence Evaluation
## Implementation Report

**Branch:** `Sprint_4` · **Date:** 2026-12-08 · **Author:** Akash Singh (with Claude Code)
**Verdict:** **PASS** — all nine PRD categories tested live, client matching verified against actual firm clients, ambiguous/unknown matches handled safely, confidence decisions persisted, Review Queue handoff verified, tenant/firm isolation verified. **No production code was added in Phase 4**: the audit found the required capability already present in existing services, and the phase was executed as verification (unit + live E2E) per the brief's "reuse existing services. Do not create duplicate implementations."

---

## 1. Audit findings — what already existed (reused, not duplicated)

| Concern | Existing implementation | Location |
|---|---|---|
| Document classification | `DocumentTypeClassifier` — 16 `DocumentType`s, signal-list scoring (`confidence = distinct-matched / total-signals`), UNCLASSIFIED when < 0.5 or a tie inside the 0.15 band; filenames are **never** a signal. 16 types → exactly 9 `ClassificationCategory` values (asserted by test) | `capture-service/.../classification/DocumentTypeClassifier.kt`, `DocumentType.kt` |
| Client matching | `ClientMatcher` layered decision tree: (1) no candidates → UNMATCHED (never creates a client); (2) owning-client-file anchor (0.95 MATCHED / exact-elsewhere → AMBIGUOUS / dissimilar name → REVIEW 0.9); (3) exact layers reg no / client ref / name → 1.0, multi-hit → AMBIGUOUS; (4) composite `0.50·nameSim + 0.25·postcode + 0.15·email + 0.10·phone`, match ≥ 0.80, review floor ≥ 0.50 | `capture-service/.../matching/ClientMatcher.kt`, `NameSimilarity.kt` (Levenshtein ratio, legal-suffix strip) |
| Candidate source / tenancy | `ClientRecordRepositoryJdbc` — read-only, `SELECT … FROM tenant_common.clients WHERE tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL` (and a `client_files` ownership join scoped identically). Reg no / ref read from `clients.metadata` JSONB keys `registration_number` / `client_reference`. **Never writes to `clients`** | `capture-service/.../matching/ClientRecordRepositoryJdbc.kt` |
| Metadata extraction | `MetadataExtraction` — 34 label-anchored fields + UK postcode/email/phone regexes; conflict flags | `capture-service/.../extractor/MetadataExtraction.kt` |
| Confidence + routing | `ConfidenceEvaluator` gate engine: gate 1 matching terminal status (AMBIGUOUS/UNMATCHED are terminal), gate 2 classification floor **0.90**, gate 3 matching floor **0.95**, gate 4 OCR-quality floor **0.70**, gate 5 metadata-completeness floor **0.50** (7 key fields) + CONFLICT_FLAGS {MULTIPLE_COMPANY_NAMES, MULTIPLE_REG_NUMBERS, MULTIPLE_DATES, MULTIPLE_VAT_NUMBERS, AMBIGUOUS_AMOUNT, AMBIGUOUS_FY}. Decision ∈ {AUTO_PROCESS, REVIEW_REQUIRED, UNMATCHED, AMBIGUOUS, PROCESSING_FAILED}; every non-AUTO decision upserts `document_review_queue` and seals an audit row | `capture-service/.../confidence/ConfidenceEvaluator.kt` |
| Orchestration | Kafka chain on **existing** topics — no new topics created: `haawks.documents.captured` → OCR → `haawks.documents.ocr-completed` → `OcrMetadataExtractionService` + `ClassificationMatchingService` → `document_classification` row → `DocumentClassifiedEvent` (gated by `CAPTURE_CLASSIFIED_PUBLISH_ENABLED`, inspected: **true** on the running service) → `haawks.documents.classified` → `ConfidenceEvaluationService` → `document_confidence` row + review queue | `capture-service/.../DocumentCaptureProcessingService.kt` et al. |
| DB entities | `tenant_common.document_classification`, `document_confidence`, `document_review_queue`, `extraction_results` (all existed via migrations; **no schema changes in Phase 4**) | `services/core-app/src/main/resources/db/migration/V1…V5` |

**Gaps found: none in production code.** Limitations are environmental (documented in §5), not code defects.

## 2. What was done in this phase

1. **Unit verification** — re-ran the engine suites against the live broker/DB where applicable: 121 tests, 0 failures/errors/skipped (see `PHASE_4_TEST_EXECUTION_REPORT.md`).
2. **Live E2E with 16 representative sample documents** covering all nine PRD categories plus six matching scenarios, through the real upload → outbox → Kafka → OCR → classification → confidence → review-queue path (see `PHASE_4_TEST_CASES.md`, `PHASE_4_CLASSIFICATION_REPORT.md`, `PHASE_4_CLIENT_MATCHING_REPORT.md`).
3. **Isolation & safety probes** — cross-tenant homonym client, never-create-unknown-client, no cross-firm assignment (see `PHASE_4_CLIENT_MATCHING_REPORT.md` §5).
4. **Environment toggles** (no code change): started core-app with `HAAKWS_OUTBOX_KAFKA_ENABLED=true` and capture-service with `CAPTURE_CLASSIFIED_PUBLISH_ENABLED=true` + `OCR_ENABLED=true` so the full chain ran.

## 3. Results summary (live, 2026-12-08)

- **16/16** documents produced `extraction_results` (15× NATIVE_PDF, 1× TESSERACT for the PNG image — proving the image OCR path), `document_classification` and `document_confidence` rows.
- Decisions: **11 AUTO_PROCESS, 3 REVIEW_REQUIRED, 1 AMBIGUOUS, 1 UNMATCHED** (16 total) — exactly the intended spread.
- **5/5** non-AUTO decisions carry a `document_review_queue` row (status PENDING, human-readable gate reasons, suggested client where a candidate exists).
- All 9 PRD categories observed live (`IDENTITY_AML, ENGAGEMENT_LETTERS, SOURCE_FINANCIAL_RECORDS, COMPLIANCE_OUTPUTS, FILING_EVIDENCE, CLIENT_APPROVALS_SIGNATURES, WORKING_PAPERS, ADVICE_CORRESPONDENCE, INTERNAL_FIRM_RECORDS`).
- All matched clients resolved to the **same tenant+firm** as the documents; the cross-tenant homonym `viyam` was never matched; no client was created for the unknown name.
- Audit trail: `document_review.enqueued` ×5 sealed in `tenant_common.audit_events` (hash-chained); outbox carried 29 published `document.captured` payloads for the runs (deduped per `eventId`).

## 4. Operational incident (documented, root-caused, resolved)

Two "PROCESSED-without-extraction" stalls hit the run and were both root-caused to **consumer-group contamination**, not pipeline defects:

1. **First stall (13 of 16):** an earlier OCR-off capture-service instance had consumed part of the first batch, advanced offsets and marked jobs `PROCESSED` without OCR rows. Fixed by re-driving with fresh nonce bytes (new sha256 → new capture events) against a confirmed single OCR-enabled consumer.
2. **Second stall (6 of 16):** a `@SpringBootTest` run of the capture-service module joined the **live** `capture-service` consumer group on the local broker; its test JVMs consumed the remaining captured events and marked the jobs `PROCESSED` without running real OCR. Fixed the same way — re-drive with new nonce content once the group was clean.

**Prevention note for future E2E runs:** never run capture-service Spring integration tests while the live broker is mid-E2E, or give test contexts a dedicated group id. This is a test-hygiene issue, not a product bug (the service itself dedupes by `(tenant, eventId)` + sha256 as designed).

## 5. Known limitations / TODOs

See `PHASE_4_TODO.md` — highlights: registration-number / client-reference layers are unit-tested but could not be live-verified (no real firm client in this environment carries `registration_number`/`client_reference` metadata); Review Queue **UI** and **Automatic Filing** remain out of scope per the brief; out-of-scope modules untouched; document lifecycle statuses unchanged.
