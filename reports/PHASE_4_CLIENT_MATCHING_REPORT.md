# PHASE 4 — Client Matching & Isolation Report

## 1. Matcher (audited, not modified)

`ClientMatcher` operates over candidates loaded by `ClientRecordRepositoryJdbc`, which is **firm-scoped** (`WHERE tenant_id = :tenantId AND firm_id = :firmId AND deleted_at IS NULL`) and read-only — it can never write to `clients` or assign across firms. Decision layers, highest authority first:

1. **No candidates → UNMATCHED** (a new client is *never* created — verified live, §4).
2. **Owning-client-file anchor** (when uploaded into a client's file):
   - extracted evidence points at the owner (absent / exact / similar) → MATCHED 0.95 + corroboration
   - an EXACT identifier (reg no / ref / name) hits a *different* client → **AMBIGUOUS** `[owner, thatClient]` — never a pick
   - extracted name dissimilar to owner → REVIEW_REQUIRED(owner) 0.9 (third-party content in a client file)
3. **Exact layers**: company registration number (digits-only) / client reference / exact name (case-insensitive) → MATCHED 1.0; any layer hitting >1 distinct client → AMBIGUOUS.
4. **Composite**: `0.50·nameSimilarity + 0.25·postcode + 0.15·email + 0.10·phone` (weights from `ClientMatchingProperties`); MATCH when ≥ 0.80, REVIEW when ≥ 0.50, else UNMATCHED. `NameSimilarity` is a Levenshtein ratio on normalized names (trailing legal suffixes LTD/LIMITED/PLC/LLC/INC/CO/& CO/& stripped).

## 2. Live matching results (real firm clients, 2026-12-08)

The tenant's actual client roster (8 clients, firm `511d555c…`): `AUDIT Main 034115`, `AUDIT RBAC 034115`, `AUDIT Solo 034115`, `P3 Browser 152239`, `kixeve`, `sobem`, `tapaj epaiy`, `viyam`.

| Scenario | Fixture | Live outcome | Evidence |
|---|---|---|---|
| Exact name | match10 | MATCHED `AUDIT Main 034115` @1.00 → AUTO_PROCESS | `matching_status=MATCHED`, client id `924b783b…` |
| Multiple similar names, right one picked | match11 | MATCHED `AUDIT Main 034115` @1.00 — **not** the similar-named `AUDIT RBAC`/`AUDIT Solo` 034115 clients | only `924b783b…` ever appears as a matched id across 16 docs |
| Unknown client | match12 | UNMATCHED @0.00 → review queue, suggested client = none | `clients` count for `Zetawave` = 0 after run |
| Name variation | match13 | `Sobem Limited` ↔ `sobem`: composite 0.70 → REVIEW_REQUIRED (above 0.50 floor, below 0.80 match threshold) | review-queue reason: "COMPOSITE_REVIEW: sobem scored 0.7 — under the 0.8 match threshold; a human confirms" |
| Multiple matches (conflict) | match14 | AMBIGUOUS @0.00, `matched_client_id` NULL | reason: "MULTIPLE_CLIENT_MATCHES: 2 viable candidates — no arbitrary pick" |
| Conflicting metadata | match15 | MATCHED `sobem` @1.00 (client-name layer) but decision REVIEW_REQUIRED due to classification 0.71 + MULTIPLE_COMPANY_NAMES/MULTIPLE_DATES + completeness 0.43 | all three gates recorded in `review_reason` |
| Owning-file anchor | 10 fixtures | uploaded into inbox → exact `Client Name: viyam` → MATCHED `viyam` @1.00; match14 uploaded **into viyam's file** → anchor-vs-exact conflict → AMBIGUOUS | see `ClientMatcherTest` cases + live rows |

## 3. Registration-number / client-reference layers — live status: **unit-verified only**

`ClientMatcherTest` covers: reg-no exact match with leading zeros preserved; digits-only reg compare; exact client-ref (case-insensitive); two clients sharing a reg no → AMBIGUOUS; layers skipped when evidence absent. **Limitation:** no real client in this environment carries `registration_number` / `client_reference` metadata keys (all 8 clients have empty metadata JSONB for those keys — verified by query), so these layers could not be exercised live. This is a data limitation, not a code gap; see `PHASE_4_TODO.md`.

## 4. Security & isolation verification

- **Never auto-create:** after the unknown-client document (match12), `SELECT count(*) FROM tenant_common.clients WHERE name ILIKE '%zetawave%'` → 0. The matching path has no INSERT into `clients` at all (repository is read-only by construction).
- **No cross-firm / cross-tenant assignment:** `isolation.sql` joined every non-null `matched_client_id` from the 16 classification rows back to `clients` — all resolved to tenant `b8daa2b1…` / firm `511d555c…`, identical to the documents' tenant/firm. The DB additionally holds a **homonymous `viyam` in a different tenant** (`60ef2cc2…` / `32edd4c6…`); all ten "viyam" fixtures matched the same-tenant client (`a4372ea5…`) and never the cross-tenant one.
- **Tenant-scoped queries:** both candidate queries (roster + owning-file) are `tenant_id`+`firm_id`-scoped and respect RLS; a wrong/absent WHERE clause returns zero rows, i.e. **fail-closed** — the repository's KDoc documents this deliberately.
- **No unauthorized client disclosure:** matching output exposes only `matched_client_id` + confidence + reasons; the full client record (address/phone/notes) is not written into any pipeline table.
- **Mandatory review not bypassed:** AMBIGUOUS/UNMATCHED are terminal at confidence gate 1 — 0 of 16 auto-processed on those paths.

## 5. Verdict

Client matching works against the firm's actual clients on every matching axis that has data in this environment (exact name, variation, composite, ownership-conflict, unknown, similar-named disambiguation). Tenant/firm isolation and the never-create rule verified by negative probes. **PASS** (live), with the reg-no/ref live-coverage caveat tracked in the TODO.
