# Phase 1 — General Inbox Upload · Test Execution Report

**Date:** 2026-12-08
**Environment:** local `bootRun` of identity-service (:8082) + core-app (:8080),
shared team PostgreSQL `201.18.201.83:5432/haawks` (flyway now at v32),
shared team Wasabi bucket `haawks-decloud-documents`.

All results below are real executions captured this session — no fabricated
test output.

---

## 1. Backend unit + regression tests (Gradle / JUnit 5, MockK)

Command:
```
./gradlew :services:core-app:test \
  --tests "com.haawks.core.service.ClientFileInboxUploadTest" \
  --tests "com.haawks.core.service.DocumentCaptureTest"
```

Result (from `build/test-results/test/*.xml`):

| Suite | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| `ClientFileInboxUploadTest` | **12** | 0 | 0 | 0 |
| `DocumentCaptureTest` | **8** | 0 | 0 | 0 |

- `ClientFileInboxUploadTest` = 10 pre-existing + 2 new folder-path tests
  (A11 / A12 in the test-cases report).
- `DocumentCaptureTest` L262 assertion updated to the new String-binding
  contract (`p["cfid"]` binds as text) and passes.

The earlier full `:services:core-app:test` run (before the `folderId` parameter
was added) was `BUILD SUCCESSFUL`. After adding the `folderId?` parameter, the
two re-run suites above are green.

## 2. Frontend tests (Vitest)

Command: `cd clients/web && npx vitest run`

```
 Test Files  14 passed (14)
      Tests  77 passed (77)
```

Type check: `npx tsc --noEmit` — clean.

## 3. Live integration (public API + shared DB)

Fixture: seeded E2E firm `owner@haawks.test` / `HaawksAdmin#2026`
→ ACTIVE FIRM_ADMIN, tenant `b8daa2b1-…`, firm `511d555c-…`.
The disposable PENDING firm `ph1inbox-…@verify-onb.test` was used for the
active-account negative.

### 3.1 Inbox uploads (`POST /api/v1/inbox/upload`)

| Doc | HTTP | `clientFileId` | `captureStatus` |
|---|---|---|---|
| ph1-inbox-pdf-…pdf | 201 | `null` | `CAPTURED` |
| ph1-inbox-docx-…docx | 201 | `null` | `CAPTURED` |
| ph1-inbox-xlsx-…xlsx | 201 | `null` | `CAPTURED` |
| ph1-inbox-jpg-…jpg | 201 | `null` | `CAPTURED` |
| ph1-inbox-png-…png | 201 | `null` | `CAPTURED` |
| ph1-inbox-empty-…pdf | 400 | — | — |
| ph1-inbox-unsupported-…html | 400 | — | — |

**DB evidence (read-only `psql` on the shared DB):**

- `files` rows: `client_file_id IS NULL` = t, `folder_id IS NULL` = t,
  `tenant_id` / `firm_id` = the caller's, `storage_key`
  = `b8da…/511d…/inbox/<docId>-<name>` for all 5.
- `document_captures` rows: `client_file_id` = empty (NULL),
  `upload_source` = `inbox`, `status` = `CAPTURED`.

### 3.2 Mode-B regression (`POST /api/v1/client-files/{cfid}/upload`)

| Case | HTTP | `clientFileId` | `files.folder_id` | `upload_source` |
|---|---|---|---|---|
| no folder | 201 | `bcffc156-…` | NULL | `client_file_upload` |
| nested folder | 201 | `bcffc156-…` | `1bdbd1bf-…` | `client_file_upload` |

Both `document_captures` rows carry `client_file_id = bcffc156-…`
(the real client file) and `upload_source = 'client_file_upload'`.

### 3.3 Security negatives

| Case | Expected | Observed |
|---|---|---|
| Cross-tenant Mode-B (owner → client file of tenant `1e95…`) | 403 | ✅ `403 "Client file not found"` |
| Spoofed `X-Tenant-Id` / `X-Firm-Id` on inbox upload | ignored; row under caller's own tenant/firm; 0 rows in forged tenant | ✅ 201 under `b8da…/511d…`; `SELECT count(*) … WHERE tenant_id='1e95…' AND original_name LIKE 'ph1-%'` = **0** |
| PENDING (deactivated) account → inbox upload | 403 | ✅ `403 "Account is deactivated"` |

### 3.4 Wasabi object presence

The Wasabi PUT is evidenced **indirectly**: the service PUTs the object
before the `files` insert and compensates (deletes) on failure, so a 201 with
a persisted `storage_key` implies the object exists. No S3/Wasabi CLI or
boto3 client is installed on this host, so the bucket listing could not be
verified directly. This is recorded here as an unverified-but-consistent
step, not as a confirmed object listing.

## 4. Blocked / not-executed items (recorded, not skipped silently)

| Item | Reason | Status |
|---|---|---|
| Direct Wasabi bucket listing | No `aws`/`mc`/`boto3` on host | Not executed (evidenced indirectly, §3.4) |
| `GET /api/v1/inbox` read/listing | **Explicitly deferred** to a separate task per instruction | Not in scope |
| Kafka DLQ proof for capture-service uuid-binding defect | Parked from a prior task; out of this scope | Parked |
| Flipping a PENDING user to ACTIVE to run a positive inbox upload under the *newly-registered* firm | The activation path stores the code in shared Redis / shared-DB `users.status`, both gated by the shared-resource guard; the seeded `owner@haawks.test` ACTIVE fixture was used instead, so no shared state was mutated | Worked around via the sanctioned E2E fixture |

## 5. Acceptance-criteria traceability

| Criterion | Evidence |
|---|---|
| Inbox `client_file_id = NULL` | §3.1 DB rows (`cfid_null = t`) |
| `upload_source = 'inbox'` | §3.1 capture rows |
| No fake client / Client File | `uploadInbox` accepts no client id; no `client_files`/`client_parties` insert |
| Capture event omits `clientFileId` | Unit A3 (outbox payload has no key) |
| Client-file uploads still work | §3.2 + unit A4 |
| Tenant/firm from JWT, never input | §3.3 spoof check (0 rows in forged tenant) |
| Validation / SHA-256 / magic-byte / size / storage / capture preserved | §3.1 400s; unit A5–A7 |
| No lifecycle status changes | capture rows go PENDING→CAPTURED exactly as before |
| No Review Queue / auto-filing implemented | not present in diff |
| UI processing message (not a live listing) | `SelectFilesModal` `completeNote` copy |
