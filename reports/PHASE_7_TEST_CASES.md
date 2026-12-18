# PHASE 7 — Automatic Filing & Final Document Placement · Test Cases

Backend: `services/capture-service/src/test/java/com/haawks/capture/filing/`
(`FilingServiceIntegrationTest`, `ReviewQueueFilingIntegrationTest`) run against a real
H2 `tenant_common` schema — no mocks of the stores, so the DB state machine + RLS-style
scoping are exercised for real. Frontend: `ReviewQueue.test.tsx` filing cases.

## Placement (correct destination)

| # | Case | Input | Expected |
|---|---|---|---|
| P1 | Auto-filing places the doc | approved doc, resolved client + FY + category | `files.folder_id` → `<root>/FY <year>/<category>` leaf; `document_filing.status=FILIED`, `final_folder_path` set, `last_error` null |
| P2 | Approved doc files | APPROVED row + suggested/assigned client | FILIED; audit `document_filing.completed` sealed with destination detail |
| P3 | Correct client/file/FY/category/parent | each destination component | verified in `FilingServiceIntegrationTest` (wrong/missing → not placed) |
| P4 | Reuses an existing FY folder | a manual "FY 2025/26" folder already present | the existing folder is reused (no second folder); placement targets it |
| P5 | Manual + template coexist | manual subfolder + template category | one folder per path (unique index); no duplicate |

## Idempotency + failures

| # | Case | Input | Expected |
|---|---|---|---|
| I1 | Duplicate event | file() called twice on a FILIED doc | second call returns the record, no re-move, no 2nd row (`rowCount` stable) |
| I2 | Retry a failed filing | FAILED record + corrected input | FILING → FILIED, `attempts` incremented, `last_error` cleared |
| I3 | Failure recorded | Wasabi/DB-style failure | `FAILED` with `last_error`; the decision stands; retryable |
| I4 | Undeterminable FY | no extraction + no correction | `EXCEPTION` "financial year not determinable" — never guessed |
| I5 | Unresolved client | APPROVED, no assigned/suggested client | `FAILED` "no resolved client" |
| I6 | Unauthorized folder | actor without a write grant, no `*` role | `FAILED` "no write grant on client file" |

## Wasabi + provenance

| # | Case | Expected |
|---|---|---|
| W1 | Original object untouched | after filing, `files.storage_key` is identical (no move/duplicate); preview/download still resolve |
| W2 | Provenance recorded | `document_filing` carries original filename, storage key, doc/client/tenant/firm id, final folder, capture + filing timestamps, method, approver + filer |

## Frontend (ReviewQueue.test.tsx)

| # | Case | Expected |
|---|---|---|
| F1 | Filing status + destination | `filingLocation` shows status / final folder / FY / filed-at / source ref |
| F2 | Retry a failed filing | FAILED + lastError shown; "Retry filing" → `fileDocument('doc-1','STAFF_ASSISTED')` |
| F3 | No filing record (404) | a genuine 404 `AxiosError` renders the empty state, not an error |
