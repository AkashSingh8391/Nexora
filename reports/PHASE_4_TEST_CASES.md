# PHASE 4 — Test Cases

Live E2E fixtures (uploaded via `POST /api/v1/inbox/upload` as the tenant owner, except `match14` → `POST /api/v1/client-files/<viyam-file>/upload`), 16 documents total: 9 PRD-category representatives + 6 matching scenarios + 1 image (Tesseract OCR path).

| # | Fixture | Upload path | Intent | Expected classification | Expected matching | Expected decision |
|---|---|---|---|---|---|---|
| 1 | `cat1_identity` (PASSPORT) | inbox | PRD cat 1 IDENTITY_AML | PASSPORT / IDENTITY_AML, ≥0.5 | MATCHED `viyam` (client-name exact) | AUTO_PROCESS |
| 2 | `cat2_engagement` | inbox | PRD cat 2 ENGAGEMENT_LETTERS | ENGAGEMENT_LETTER | MATCHED `viyam` | AUTO_PROCESS (or REVIEW if class conf < 0.90 — live result: 0.83 → REVIEW_REQUIRED) |
| 3 | `cat3_invoice` | inbox | PRD cat 3 SOURCE_FINANCIAL_RECORDS | INVOICE | MATCHED `viyam` | AUTO_PROCESS |
| 4 | `cat4_vat` | inbox | PRD cat 4 COMPLIANCE_OUTPUTS | VAT_RETURN | MATCHED `viyam` | AUTO_PROCESS |
| 5 | `cat5_filing` | inbox | PRD cat 5 FILING_EVIDENCE | FILING_CONFIRMATION | MATCHED `viyam` | AUTO_PROCESS |
| 6 | `cat6_approval` | inbox | PRD cat 6 CLIENT_APPROVALS_SIGNATURES | SIGNED_APPROVAL | MATCHED `viyam` | AUTO_PROCESS |
| 7 | `cat7_recon` | inbox | PRD cat 7 WORKING_PAPERS | RECONCILIATION | MATCHED `viyam` | AUTO_PROCESS |
| 8 | `cat8_advisory` | inbox | PRD cat 8 ADVICE_CORRESPONDENCE | ADVISORY_LETTER | MATCHED `viyam` | AUTO_PROCESS |
| 9 | `cat9_policy` | inbox | PRD cat 9 INTERNAL_FIRM_RECORDS | FIRM_POLICY | MATCHED `viyam` | AUTO_PROCESS |
| 10 | `match10_exact` (BANK_STATEMENT) | inbox | Exact-name matching against a real firm client | BANK_STATEMENT | MATCHED `AUDIT Main 034115` @1.00 | AUTO_PROCESS |
| 11 | `match11_composite` (PAYROLL) | inbox | Composite name+postcode+email | PAYROLL | MATCHED (composite) | AUTO_PROCESS or REVIEW per threshold |
| 12 | `match12_unknown` (INVOICE) | inbox | **Unknown client — must NOT be created** | INVOICE | UNMATCHED | UNMATCHED → review queue, no client write |
| 13 | `match13_variation` (VAT_RETURN) | inbox | Name variation (`Sobem Limited` vs client `sobem`) | VAT_RETURN | REVIEW_REQUIRED (similar-name floor) | REVIEW_REQUIRED → review queue |
| 14 | `match14_ambiguous` (TAX_COMPUTATION) | **viyam's client file** | Exact name of *another* client uploaded into one client's file → conflicting signals | TAX_COMPUTATION | AMBIGUOUS | AMBIGUOUS → review queue, no auto-assignment |
| 15 | `match15_conflicting` (SELF_CERTIFICATION) | inbox | Two company names + two dates in one document | SELF_CERTIFICATION | MATCHED via `sobem` but CONFLICT flags | REVIEW_REQUIRED → review queue |
| 16 | `cat16_tesseract_email` (EMAIL_CORRESPONDENCE, **PNG**) | inbox | Image OCR (Tesseract) path, not native-PDF | EMAIL_CORRESPONDENCE | MATCHED `viyam` | AUTO_PROCESS |

## Matching scenario matrix (as required by the brief)

| Scenario | Fixture | Assertion verified live |
|---|---|---|
| Exact name | `match10` | `AUDIT Main 034115` exact → MATCHED @1.00 |
| Name variation | `match13` | `Sobem Limited` ↔ `sobem` (legal-suffix strip + Levenshtein) → below match threshold → REVIEW, suggested client `sobem` |
| Unknown client | `match12` | `Zetawave Systems Ltd` → UNMATCHED; `SELECT count(*) FROM clients WHERE name ILIKE '%zetawave%'` = **0** (never created) |
| Similar names | `match10` vs `match11`/`match13` | Distinct real clients `AUDIT Main 034115`, `AUDIT RBAC 034115`, `AUDIT Solo 034115` coexist; each fixture matched only its intended client (10 & 11 → `AUDIT Main 034115`, confidence 1.00; no bleed into the other two) |
| Multiple matches | `match14` | Owning-file anchor (`viyam`) vs exact name of another client (`AUDIT Main 034115`) → AMBIGUOUS, `matched_client_id` NULL, suggested `viyam` (the owner) |
| Conflicting metadata | `match15` | `MULTIPLE_COMPANY_NAMES` + `MULTIPLE_DATES` flags raised; decision REVIEW_REQUIRED (gate reasons persisted in review-queue `review_reason`) |
| Cross-firm / cross-tenant | all 16 | Every `matched_client_id` resolves to tenant `b8daa2b1…`/firm `511d555c…` — the same tenant/firm as every document (query in §5 below). A homonymous `viyam` in a *different* tenant (`60ef2cc2…`) was never matched |

## Unit/integration suites (re-run, green)

- `DocumentTypeClassifierTest` — 19 tests (one per PRD category + filename-not-a-signal + LOW_CONFIDENCE + TYPE_TIE + determinism + "exactly 9 categories").
- `ClientMatcherTest` — 19 tests (reg-no exact incl. leading zeros; client-ref exact; name-variation floor; 1-letter typo not auto-matched; duplicate reg no → AMBIGUOUS; two composite-viable → AMBIGUOUS; no candidate → UNMATCHED; owning-file anchoring; owning-file vs exact-elsewhere → AMBIGUOUS).
- `ConfidenceEvaluatorTest` — 14 tests (each gate + CONFLICT flags + terminal matching statuses + completeness floor).
- Pipeline suites: `ClassificationMatchingConsumer/Pipeline`, `ConfidenceConsumer/Pipeline`, `OcrCompletedPipelineE2E`, `MetadataExtractionPipeline`, `ReviewQueueServiceTest`, `ReviewStaffApiTest` (staff API decision path — HTTP lifecycle of the review queue).

## Verification queries (read-only, live DB)

- `rep-counts.sql` → classification=16, confidence=16, extraction=16, review_queue=5
- `rep-cls.sql` / `rep-conf.sql` / `rep-extr.sql` → per-fixture rows (fixtures' docIds in `/tmp/phase4-fixtures/document-ids.json`)
- `rep-rq.sql` → 5 PENDING review rows with gate reasons
- `rep-audit.sql` → `document_review.enqueued` ×5 in `audit_events`
- `isolation.sql` → all matched clients share one tenant+firm
- `never-created.sql` → 0 clients named Zetawave
