# PHASE 6 — Staff Correction & Document Approval · Test Cases

Seam: `clients/web/src/features/workspace/ReviewQueue.test.tsx` mocks
`lib/api/review` (`reviewApi`) + `lib/api/clients` (`clientsApi.list`) and renders the real
pages over a real `QueryClient` (retry: false). Backend behaviour is asserted through the
mock call shapes (they are the `/api/v1/staff` request shapes).

## §2 Metadata correction

| # | Case | Input | Expected |
|---|---|---|---|
| M1 | Save a metadata correction | edit `financialYear` 2025/26 → 2026/27, click Correct | `reviewApi.correct('doc-1', { field:'financialYear', value:'2026/27' })` called; "Correction saved" toast; original value still shown |
| M2 | Original preserved | after M1 | the extracted original remains visible (read-only line); the history row shows original → new |
| M3 | Invalid metadata (400) | `reviewApi.correct` rejects with "field not correctable" (400) | field-level error "field not correctable" shown; no crash |
| M4 | Read-only role | `canWrite=false` | fields render read-only; no Correct button |

## §3 Classification correction

| # | Case | Expected |
|---|---|---|
| C1 | Change type/category + save | `reviewApi.decide('doc-1', { decision:'CORRECTED', assignedDocumentType/assignedCategory })` |
| C2 | CORRECTED requires ≥1 field | "Save & mark corrected" disabled until a correction is made; backend 400s an empty CORRECTED |
| C3 | Original classification preserved | corrected values shown alongside the pipeline's original |

## §4 Client assignment

| # | Case | Expected |
|---|---|---|
| A1 | Search firm clients | typing in the search box calls `clientsApi.list({ search, status:'ACTIVE' })` |
| A2 | Assign an existing client | pick `c-2`, confirm → `reviewApi.decide('doc-1', { decision:'CORRECTED', assignedClientId:'c-2' })`; "Client assigned" toast |
| A3 | No client creation | the panel offers only existing firm client ids / alternatives — no create affordance |
| A4 | Unauthorized assignment | a read-only role sees "Read-only — … cannot assign clients"; no mutation available |
| A5 | Cross-firm rejected | backend 403/404 on an out-of-firm client id → surfaced as an error, not assigned |

## §5 Approval / rejection

| # | Case | Expected |
|---|---|---|
| P1 | Approve | `reviewApi.approve('doc-1')`; "Document approved" |
| P2 | Idempotent approve | re-approve an APPROVED row is a safe no-op (backend re-runs filing hand-off only) |
| P3 | Reject + reason | `reviewApi.decide('doc-1', { decision:'REJECTED', notes })`; rejected docs never auto-file |
| P4 | Unresolved client not approvable for filing | approve with no assigned/suggested client → filing stage fails closed |
| P5 | Re-decide final | second decision on a FINAL item → 409 |
| P6 | Unauthorized approval | read-only reviewer → write actions gated off / backend 403 |

## §7 Audit history + persistence

| # | Case | Expected |
|---|---|---|
| H1 | Correction history | `reviewApi.corrections('doc-1')` renders field, original → new, staff, timestamp, reason |
| H2 | Decisions sealed | `reviewApi.history` shows approve/reject/correct events with actor + chainSeq |
| H3 | DB persistence | backend CorrectionServiceTest + ReviewQueueServiceTest assert the versioned rows persist (original + corrected value, version, by, when) |

## Filing surface (Phase 7 preview, wired in Phase 6 UI)

| # | Case | Expected |
|---|---|---|
| F1 | Filing status + destination | `reviewApi.filingLocation` shows status / final folder / FY / filed-at / source ref |
| F2 | Retry a failed filing | FAILED record + "Retry filing" → `reviewApi.fileDocument('doc-1','STAFF_ASSISTED')` |
| F3 | No filing record (404) | 404 (a real `AxiosError`) renders the empty state, not an error |
