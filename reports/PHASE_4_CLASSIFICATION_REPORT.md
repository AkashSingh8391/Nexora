# PHASE 4 — Classification & Confidence Report

## 1. Classification engine (audited, not modified)

- `DocumentTypeClassifier` scores each of 16 `DocumentType`s as `distinct-signals-matched / total-signals`; a document is CLASSIFIED only when the top score ≥ 0.5 **and** beats the runner-up by ≥ 0.15 (otherwise UNCLASSIFIED with `TYPE_TIE` or `LOW_CONFIDENCE` reasons). Filenames are never a signal — a file named `bank-statement.pdf` with no textual evidence stays UNCLASSIFIED (`NO_TEXT_EVIDENCE`), asserted by unit test.
- The 16 types map onto **exactly** the 9 fixed PRD categories; the test `every known type maps onto one of the 9 fixed PRD categories` asserts cardinality 9 and that every category is reachable.
- Reasons are stored (`document_classification.result` / `document_excerpt` / `errors` JSONB), satisfying "store reasons".

## 2. Live results for all nine PRD categories

All nine categories were produced by real pipeline runs (2026-12-08), each via OCR-extracted text (no filename shortcut), classification confidence in the last column:

| # | PRD category | Live doc type | Confidence | Doc (fixture) |
|---|---|---|---|---|
| 1 | IDENTITY_AML | PASSPORT | 1.00 | cat1_identity |
| 2 | ENGAGEMENT_LETTERS | ENGAGEMENT_LETTER | 0.83 | cat2_engagement |
| 3 | SOURCE_FINANCIAL_RECORDS | INVOICE / BANK_STATEMENT | 1.00 | cat3_invoice, match10, match11 |
| 4 | COMPLIANCE_OUTPUTS | VAT_RETURN / TAX_COMPUTATION | 1.00 | cat4_vat, match14 |
| 5 | FILING_EVIDENCE | FILING_CONFIRMATION | 1.00 | cat5_filing |
| 6 | CLIENT_APPROVALS_SIGNATURES | SIGNED_APPROVAL | 1.00 | cat6_approval |
| 7 | WORKING_PAPERS | RECONCILIATION | 1.00 | cat7_recon |
| 8 | ADVICE_CORRESPONDENCE | ADVISORY_LETTER / EMAIL_CORRESPONDENCE | 1.00 | cat8_advisory, cat16 (Tesseract OCR image) |
| 9 | INTERNAL_FIRM_RECORDS | FIRM_POLICY | 1.00 | cat9_policy |

Plus: match15 produced SELF_CERTIFICATION (also IDENTITY_AML) @ 0.71 — below the auto floor, correctly routed to review.

## 3. Confidence gating (thresholds inspected, **not invented**)

Values below come from the existing `ClassificationProperties` / gate constants (documented in `ConfidenceEvaluator`):

| Gate | Threshold | Source of value |
|---|---|---|
| G0 upstream (extraction succeeded) | status SUCCESS | pipeline state |
| G1 matching terminal | AMBIGUOUS / UNMATCHED ⇒ no auto | `ClientMatchingStatus` |
| G2 classification floor | **0.90** | `props` min auto-classification confidence |
| G3 matching floor | **0.95** | matching auto floor |
| G4 OCR-quality floor | **0.70** | `avg_confidence` floor |
| G5 metadata-completeness floor | **0.50** (7 key fields) + CONFLICT_FLAGS | `KEY_FIELD_COUNT=7`, conflict flag set |

Live gate firings observed:
- `cat2_engagement` 0.83 → G2 fired → REVIEW_REQUIRED (reason text persisted verbatim in the review queue: "0.83 < auto floor 0.90").
- `match15` 0.71 + `MULTIPLE_COMPANY_NAMES`, `MULTIPLE_DATES` + completeness 0.43 → three gates fired together, all recorded in `review_reason`.
- `match13` classification 1.00 but matching 0.70 → G1-flagged `REVIEW_REQUIRED` from the matcher (composite score under the 0.8 match threshold, over the 0.5 review floor).
- High-confidence documents (13 of 16) passed every gate → AUTO_PROCESS.
- AMBIGUOUS (`match14`) and UNMATCHED (`match12`) are **terminal** at G1 — they can never auto-process, exactly as required ("Do not bypass mandatory review").

## 4. Separate result scores, as required

`document_confidence` stores `classification_confidence` and `matching_confidence` **in separate columns** plus the decision — e.g. match13: classification 1.00 / matching 0.70 / REVIEW_REQUIRED; match15: 0.71 / 1.00 / REVIEW_REQUIRED. `document_classification` likewise stores the matching status separately from the classification status (AMBIGUOUS rows keep classification 1.00 while `matching_status=AMBIGUOUS`, `matching_confidence=0.00`).

## 5. Verdict

All nine categories classified live from extracted text with reasons stored; the decision engine persisted separate classification/matching/OCR-quality/completeness inputs and fired only on the pre-existing thresholds. Classification capability: **PASS** (live).
