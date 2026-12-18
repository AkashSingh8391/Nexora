# PHASE 4 — TODO / Follow-ups

Out-of-scope items are **explicitly not** included (per the brief): Review Queue UI, Automatic Filing, Search Indexing, reimplementation of OCR / Metadata Extraction, changes to document lifecycle statuses.

## Verified open items

1. **Registration-number / client-reference layers — live coverage.** Unit-tested in `ClientMatcherTest` (leading-zero preservation, digits-only compare, case-insensitive ref, duplicate → AMBIGUOUS), but not live-testable here: none of the 8 real clients carries `registration_number` or `client_reference` keys in `clients.metadata`. *Option:* add metadata to one **disposable test client** owned by this tenant, run 2 documents (exact reg hit → 1.0; two clients sharing a reg → AMBIGUOUS), then delete the test client. Not done: modifies shared `clients` data, even test rows — needs a go-ahead.
2. **Test-hygiene: capture-service `@SpringBootTest` suites join the live consumer group.** Running them while an E2E batch is in flight silently swallows live Kafka events and marks jobs `PROCESSED` without OCR (hit twice this phase). *Option:* point test contexts at an embedded/test broker or use a distinct consumer group id in test resources; guard future E2E runs by checking `kafka-consumer-groups --describe` for stray members first.
3. **OCR-failed path E2E** (from Task A, still open): no Phase 4 fixture exercised an OCR *failure* → `PROCESSING_FAILED` decision. The gate logic is unit-covered; a live negative (corrupt/scan-too-bad image) would round it out.
4. **Cleanup of Phase 4 test documents** (16 in inbox + match14 in viyam's file + their pipeline rows). Per project rules this requires user approval before touching shared data — ask before deleting; keep them as audit evidence until then.
5. **Throwaway PG smoke cluster** (`~/.tools/pgtest` :5433) is still up from Task B — stop it (`pg_ctl -D ~/.tools/pgtest/data stop`) when no longer needed.
6. **Task A leftovers** (separate phase): wire `OcrStatusBadge` into `DocDrillRow.tsx` row body with the `ocrStatus` prop; FAILED-OCR-path test (see item 3).

## Deferred / not requested

- Fuzzy cross-field matching beyond the composite (e.g. financial-period as a matching axis). Period fields are extracted but `ClientMatchingProperties` has no period weight — by design; adding one is a product decision, not a Phase 4 gap.
- Batch/threshold tuning: all thresholds in use are the pre-existing configured values (classification floor 0.90, matching floor 0.95, OCR 0.70, completeness 0.50, composite weights 0.50/0.25/0.15/0.10). No threshold was changed or invented this phase.

## Phase 4 status

- [x] Audit of classification / matching / confidence / metadata / DB / Kafka / tenancy
- [x] No duplicate implementations; zero production-code changes required
- [x] Nine PRD categories live-tested
- [x] Matching against real firm clients (exact, variation, composite, unknown, similar, multiple, conflicting)
- [x] Ambiguous/unknown handled safely (terminal → review queue, no create, no assignment)
- [x] Confidence decisions persisted (separate class/match columns, gate reasons)
- [x] Review Queue handoff verified (5 rows + `ReviewStaffApiTest`)
- [x] Tenant & firm isolation verified (join-back + cross-tenant homonym negative + fail-closed scoping)
- [x] Reports written with actual verified results
