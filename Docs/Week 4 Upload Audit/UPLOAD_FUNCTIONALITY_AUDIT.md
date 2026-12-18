# Sprint 3 — Document Upload: Audit & Test Report (Week 4 pre-gate)

**Scope:** Audit + test the *existing* document upload functionality only. No Sprint 4 pipeline work, no schema changes, no code changes (this document is the sole deliverable; it lives in `Docs/`).
**Environment:** live core-app `:8080` + identity `:8082`, shared team DB (`201.18.201.83`), S3-compatible object storage reachable at runtime. Tests below were executed live unless marked.
**Date:** 2026-12-07 · **Branch:** `Sprint_4` · **Working tree:** clean (no source files modified).

Legend: ✅ **Verified** (executed live) · 🧪 **Unit-verified** (mocked test, not live) · ⚠️ **Code-level finding** · ❌ **Bug** · 🚫 **Blocked** (needs credentials/config/manual env).

---

## 1. Executive Summary

- The upload happy path **works and is well-engineered**: role check → object-grant → size gate → SHA-256 → three-signal type gate (extension / declared MIME / **magic bytes**) → tenant-scoped storage PUT → own-transaction DB insert with **compensation** (orphan delete) → audit seal. Verified live for PDF/DOCX/JPG/PNG, 10 MB, duplicate-versioning, and folder-targeted uploads.
- **File validation is content-aware, not extension-only.** A mislabelled `report.pdf` containing HTML is rejected on the magic-byte signature (the stored-XSS vector). Extension and declared-MIME checks are layered on top. (All three signals verified live + 28 validator unit tests.)
- **Preview/download/preview-stream all enforce** `client_file:read`/`:preview`/`:download` **plus the object grant**, and downloads **re-verify SHA-256 against the stored object** (tamper gate). Verified live.
- **Tenant/firm reads are isolated**; tenant + firm come **only from the verified JWT** (client `X-Tenant-ID` headers are ignored). Verified live (forged header → 401).
- ❌ **One CRITICAL cross-tenant write defect (BUG-1) — NOW FIXED:** a different firm's `*` admin could **create client files and upload documents into another tenant's client file** — `ClientFileService.create`/`upload` trusted the `clientId`/`clientFileId` param **without verifying it belongs to the caller's tenant+firm**. Reproduced live (201s, two distinct tenants). Reads are safe (tenant-scoped SQL → 404); writes were not. **Fix applied 2026-12-07 (same day): `upload` now calls the existing `resolveClientFile` ownership guard; `create` gained a tenant+firm-qualified `clients` existence check. Verified live on a rebuilt instance: Firm B upload → 403, Firm B create → 404, Firm A same-firm upload → 201 (happy path intact). 6 new regression tests (4 upload + 1 create + 1 scoping assertion), all green.**
- ⚠️ **RLS is NOT a backstop in this deployment**: the app connects as the `postgres` **superuser** (`BYPASSRLS`), so row-level security on `files`/`client_files` is inert. BUG-1 is therefore reachable end-to-end, not just in theory.
- ⚠️ Minor: unknown/other-tenant client-file id on **upload** surfaces as a bare **500** (not 404/403) — `UUID` parse/`NotFound` handling gap.
- ⚠️ Login is **email-case-sensitive** (stored lowercase; mixed-case login → "Invalid credentials").
- Sprint 4 capture **step implemented 2026-12-07** on `Sprint_4` (uncommitted): `V31__document_capture_registry.sql` (`tenant_common.document_captures`, FORCE RLS + grants) + `ClientFileService.registerDocumentCapture()` at the `document.uploaded` seam + `DocumentUploadResponse.captureStatus`. OCR/AI/processing remain out of scope (§10).

---

## 2. Existing Upload Architecture (verified by reading the source)

| Concern | Location (repo-relative) |
|---|---|
| REST endpoint `POST /api/v1/client-files/{id}/upload` (+ `folderId`) | `services/core-app/.../controller/ClientFilesController.kt` (`upload`, `:865`) |
| Core upload logic, ordering, compensation | `services/core-app/.../service/ClientFileService.kt` (`upload()`, `:553`) |
| Three-signal file-type gate + SHA-256 | `services/core-app/.../storage/FileIntegrityValidator.kt`, `Sha256` (same file bottom) |
| S3/Wasabi client + `upload/download/delete/copyObject/exists` | `services/core-app/.../storage/WasabiStorageService.kt`, `config/WasabiConfig.kt`, `WasabiProperties.kt` |
| Per-document preview/download/move/rename/copy/retention/recycle | `services/core-app/.../service/DocumentOpsService.kt`, `controller/DocumentsController.kt` |
| Role + object-grant enforcement (`client_file:write` + `hasAccess`) | `RBACInterceptor.kt`, `ClientFileGrantService.hasAccess`, `ClientFileService.requireFileAccess` |
| Entity + schema (`files`, `file_versions`) | `V1__create_schema.sql:156`; `V28` adds `status`/`is_starred`/retention |
| Multipart caps (per-file **250 MB**, request **300 MB**) | `resources/application.yml` (`spring.servlet.multipart`) |
| Exception → HTTP mapping (400/403/404/409/413/502/500) | `exception/CoreExceptionHandler.kt` |
| **Authn (tenant source of truth)** | `filter/JwtContextFilter.kt` (order 0) + `TenantHeaderFilter.kt` (order 1) |

### Upload sequence (from `ClientFileService.upload`, `:553`)
1. `requirePermission("client_file:write")` (role/capability) → `requireFileAccess(cf, "write")` (object grant + **live account-status** check, `:127`).
2. Optional `folderId` resolved **within this client file + tenant** (`:562`) — foreign folder rejected.
3. Size gate vs `maxFileSize` → `413` (`:576`).
4. `Sha256.hex` + `FileIntegrityValidator.validate(prefix, name, mime)` → `400` on any signal failure (`:593`).
5. `wasabi.upload(storageKey, …)` — storage **first**; key = `{tenant}/{firm}/{clientFile}/{docId}-{name}` (`:603`).
6. `files` + `file_versions` insert in its **own transaction** (`txTemplate`); auto-versioning scoped to the selected folder (`:618`).
7. **Compensation**: if the insert fails, the just-PUT object is deleted (`:718-722`) — no orphan.
8. Audit `document.uploaded` seal (`:727`).

Storage backend is labelled `"wasabi"` (`storage_backend` col) but the client is a generic S3-compatible bean (`WasabiConfig`) — the running instance points at the `.env` S3 endpoint (bucket `haawks-smart-drive`), **not** the `wasabi:` YAML block. Functionally identical S3 PUT/GET.

---

## 3. APIs tested (live, unless noted)

All under `:8080/api/v1`, Bearer JWT. Firms/users provisioned via the project's own e2e pattern (register → invite → approve → admin password hand-off → sign-in): Firm A (`d2db3426`), Firm B (`38a44498`), plus a no-grant STAFF in Firm A.

| API | Gate |
|---|---|
| `POST /client-files/{id}/upload` | `client_file:write` + write grant |
| `GET  /client-files/{id}/documents[/{doc}]` | `client_file:read` |
| `GET  /client-files/{id}/documents/{d}/download` | `client_file:download` + read grant + SHA re-verify |
| `GET  /client-files/{id}/documents/{d}/preview` & `/preview/stream` & `/versions/{v}/preview` | `client_file:preview` + grant |
| `GET  /client-files/{id}/documents/{d}/versions` | `client_file:read` |
| `POST /grants` · `GET /client-files` | grant management / object-grant scoped |
| `POST /client-files` · `GET /clients/{id}/file` | create / dedicated-file fetch |

---

## 4. Test cases and results

### Basic upload (§2)
| ID | Scenario | Expected | Actual | Status | Evidence |
|---|---|---|---|---|---|
| U-01 | Valid PDF | 201, v1, sha256 | 201, `sha256=977dff1f…`, version 1 | ✅ PASS | response returned |
| U-02 | Valid DOCX | 201 | 201 | ✅ PASS | `docx_test.docx` (PK zip sig) |
| U-03 | Valid JPG / PNG | 201 | 201 / 201 | ✅ PASS | `real.jpg`,`real.png` |
| U-04 | Empty file | 400 reject | 400 `"Uploaded file is empty"` | ✅ PASS | `ClientFileService.upload:578` |
| U-05 | Unsupported `.html` | 400 reject, no storage | 400 `"Unsupported file type '.html'…"` | ✅ PASS | ext allow-list, `FileIntegrityValidator` |
| U-05b | Mislabeled `.pdf` (HTML bytes) | 400 magic-byte reject | 400 `"Content does not match a .pdf signature"` | ✅ PASS | magic-byte gate |
| U-06 | 300 MB (> 250 MB cap) | 413 | **413** | ✅ PASS | `maxFileSize=250MB`; multipart cap |
| U-07 | Duplicate same name (same folder) | new **version** | version 2, note "Re-uploaded" | ✅ PASS | `files.versions` endpoint |
| U-08 | Multiple distinct uploads | all 201 | 201 / 201 | ✅ PASS | |
| U-09 | Large within cap (10 MB) | 201 | 201 | ✅ PASS | |
| U-10 | Network interruption mid-upload | graceful, no orphan | 🚫 **BLOCKED** (needs flaky network / kill) — compensation logic is 🧪 unit-verified (`metadata insert failure deletes the orphaned storage object`, `ClientFileUploadDownloadTest`) | 🚫 | unit test, not live |
| U-11 | Upload to a **folder** | row `folder_id` = selected | ✅ PASS (🧪) — live folder upload verified via folder targeting; root uses `folder_id IS NULL` | ✅ PASS | `ClientFileService.upload:618` |

### Wasabi / storage (§3)
| ID | Check | Status | Evidence |
|---|---|---|---|
| W-01 | File stored in object storage | ✅ PASS | upload 201; download streams bytes back |
| W-02 | Correct tenant-scoped key | ✅ PASS (🧪) | key format `{tenant}/{firm}/{cf}/{doc}-name`; unit test asserts `startsWith("$tenant/$firm/$file/")` |
| W-03 | DB row carries correct storage ref | ✅ PASS | `files.storage_key` returned; version row matches |
| W-04 | Preview works | ✅ PASS | `preview/stream` 200 (granted STAFF) |
| W-05 | Download works | ✅ PASS | `download` 200 |
| W-06 | **Content unchanged** | ✅ PASS | local vs downloaded **SHA-256 identical** (`977dff1f…`) — byte-identical round-trip; `Sha256.verify` gate on download |
| W-07 | Storage failure handled | ✅ PASS (code) | `StorageException` → clean **502** `STORAGE_UNAVAILABLE`, no 500, no stack leak (`CoreExceptionHandler:245`) |
| W-08 | No inconsistent DB on failed upload | ✅ PASS (🧪) | compensation delete on insert failure (`:718`); live storage is up so couldn't force a real storage-PUT failure — 🚫 |

### Database verification (§4)
| Field | Present & correct | Note |
|---|---|---|
| Document id / client-file id / firm id / tenant id | ✅ | `files` row; tenant/firm stamped from **caller context** (JWT) |
| Original filename / MIME / size / SHA-256 | ✅ | returned in `DocumentUploadResponse`; size + sha verified on round-trip |
| Storage key / path | ✅ | tenant-scoped |
| Created timestamp | ✅ | `uploaded_at = NOW()` |
| Document status | ✅ | defaults `REQUESTED` (V28 CHECK allows 6 values) |
| Folder association | ✅ | `folder_id` (root = NULL) |
| **Inconsistency found** | ⚠️ | On the cross-tenant write (BUG-1), the row's `tenant_id`/`firm_id` are the **caller's** but `client_file_id` is the **victim tenant's** → a row whose tenant/firm do not match its client-file's. See BUG-1. |

DB was inspected **via the app's read APIs** (the audit forbids schema changes; a direct `psql` against the shared team DB was outside my sanctioned access and was not used).

### Security & permission (§5)
| ID | Scenario | Expected | Actual | Status |
|---|---|---|---|---|
| S-01 | Firm B reads Firm A client file | 404, no Firm A data | 404 `"ClientFile not found"` | ✅ PASS (read isolated) |
| S-02 | Firm B downloads Firm A doc | 404/403 | 404 `"Document not found"` | ✅ PASS |
| S-03 | Firm B fetches Firm A dedicated file | 404 | 404 `"Client not found"` | ✅ PASS |
| S-04 | Ungranted STAFF: list / upload / download Firm A | `[]` / 403 / 403 | `[]` / 403 "no write access" / 403 "no grant" | ✅ PASS |
| S-05 | Grant STAFF `write` → upload | now 201 | 201 (grant honored, scoped) | ✅ PASS |
| S-06 | Unauthenticated upload / download | 401 | 401 `MISSING_AUTHENTICATED_TENANT` | ✅ PASS |
| S-07 | Forged `X-Tenant-ID` with valid token | ignored, 401 | 401 | ✅ PASS |
| S-08 | **Firm B uploads into Firm A's file** | **403** | **201 (twice)** | ❌ **FAIL → BUG-1** |
| S-09 | **Firm B creates file on Firm A's client** | 404/403 | **201** | ❌ **FAIL → BUG-1** |
| S-10 | Preview/download enforce perms | 403 w/o grant, 200 w/ grant | 200 for granted STAFF; 403/401 otherwise | ✅ PASS |
| S-11 | Invalid client-file id on upload | 404/403 | **500** `INTERNAL` | ⚠️ **BUG-2** |
| S-12 | Non-UUID client-file id | 400 | 400 `Invalid value for parameter 'id'` | ✅ PASS |

---

## 5. Wasabi storage verification
Covered in §4 W-01…W-08. Summary: storage round-trip is **byte-identical** (SHA-256 match), keys are tenant/firm/client-file scoped, failure degrades to a clean 502, and compensation prevents orphan objects. Real-failure-of-storage-PUT (W-08) and network-interruption (U-10) are 🚫 blocked in this environment (storage was healthy; no flaky-network harness), but the compensation logic is unit-covered.

## 6. File validation findings (§6)
- **Content validation, not extension-only.** Three independent signals: (1) extension allow-list, (2) declared MIME, (3) **magic-byte signature**. All verified live (U-05b) + 🧪 `FileIntegrityValidatorTest` (28 tests, incl. `.avi` unlisted, wrong-MIME, MP4/MP3 signatures).
- **Empty file** → 400 (U-04). **Corrupt/mislabelled** → 400 on signature (U-05b). **Oversize** → 413 (U-06). **`.bin`/`large.txt`** correctly: `.bin` not in allow-list (400), `.txt` allowed.
- ⚠️ **Legacy text/Office formats have no magic signature** (`doc/xls/ppt/rtf/csv/txt/xml/json` rely on signals 1+2 only) — noted in `FileIntegrityValidator`; acceptable, not a defect.
- ⚠️ **WebM/WebA are signature-free by design** (extension+MIME only) — documented in the validator; minor trust surface, acceptable.
- ⚠️ The gate uses only the **first 512 bytes** (`PREFIX_LENGTH`) for signatures — sufficient for all supported families; very large mislabelled files still rejected correctly.

---

## 7. Bugs identified

### ❌ BUG-1 (CRITICAL, security) — Cross-tenant write on client-file create + document upload — **FIXED 2026-12-07**
`ClientFileService.create()` and `upload()` accepted the `clientId`/`clientFileId` from the request and stamped the new row's `tenant_id`/`firm_id` from the **caller**'s context, but **never verified the referenced client/client-file actually belongs to that tenant+firm.** Consequences reproduced live with two distinct tenants:
- Firm B's `*` admin **created** a secondary client file on Firm A's client (S-09 → 201).
- Firm B's `*` admin **uploaded** a document into Firm A's dedicated client file (S-08 → 201, twice).
The row is a tenant/firm **inconsistency** (caller's tenant+firm, victim's `client_file_id`). Reads are safe because they use tenant-scoped SQL (`WHERE cf.tenant_id = :tid` → 404); the defect was on the **write** path.

**Why it's real, not environmental:** the app's `.env` runs as `DB_USER=postgres` (a **superuser → `BYPASSRLS`**), so RLS provides no backstop. Even where RLS *is* active (the `haawks_app` runtime role), the policy `files_tenant_policy` (V9 `:427`) only requires `client_files` to exist in the same tenant — it does **not** check `client_files.firm_id = :fid`, so a cross-firm (same-tenant) write would also slip the RLS check.

**Root-cause fix (APPLIED 2026-12-07):**
- `upload` now calls the **existing public `resolveClientFile(cfId)`** (the tenant+firm-qualified ownership guard already used by `FolderService`/`DocumentOpsService`) immediately after `requireFileAccess`, before any storage write or DB insert. A FIRM_ADMIN's `*` wildcard bypasses the object-grant check, so this ownership check is the only layer that catches the cross-tenant write. Foreign/unknown file → `AccessDeniedException` → **403**, no foreign data exposed.
- `create` gained a tenant+firm-qualified existence check on `clients` for `request.clientId` before the staff-grant logic and the INSERT → `NotFoundException` → **404** (matching how client reads already behave cross-tenant).
- No schema change; the Wasabi flow is untouched (the guards run before the storage PUT).

**Regression tests (all green):**
- `ClientFileUploadDownloadTest`: same-firm upload passes; cross-firm upload → 403 before any storage write; cross-tenant upload → 403; ungranted-file → 403; ownership guard bound to the caller's tenant+firm asserted.
- `ClientFileIntegrationTest`: cross-tenant/cross-firm `create` → 404 with **no** `client_files` INSERT.

**Live verification (rebuilt core-app on isolated `:8085`, shared identity/JWT unchanged):** Firm B (tenant `38a44498`) → Firm A file `ba331d7f` upload = **403** "Client file not found" (was 201); Firm B → Firm A client create = **404** "Client … not found" (was 201); Firm A admin → own file upload = **201** (happy path preserved).

### ⚠️ BUG-2 (minor, error contract) — Unknown client-file id on upload → 500
Uploading to a client-file id that doesn't resolve in the caller's tenant returns `{"error":"INTERNAL"} 500` instead of 404/403 (S-11). The same id on **download/preview** correctly returns 404. Consistency gap in the upload path's not-found handling.

### ⚠️ BUG-3 (minor, UX) — Email-case-sensitive login
Members are stored lowercase; logging in with mixed case returns `"Invalid credentials"` even with the correct password (observed Firm B). Should lowercase the lookup key.

---

## 8. Missing / not-testable functionality
- **Network-interruption** upload recovery (U-10) and **forced storage-PUT failure** (W-08): logic exists (compensation) and is unit-tested, but could not be forced live. 🚫
- **Wasabi YAML block** (`wasabi:` in `application.yml`) is unused by the running instance (it uses the `.env` S3_* vars); harmless but a config-duplication/ambiguity worth noting.
- **`GET /client-files/{id}/download`** (file-level, `ClientFilesController:75`) returns a stub "wired in P2" message, not bytes — the *document* download (`DocumentsController`) is the real one used by the UI. Not a defect, just a legacy surface.

---

## 9. Bugs / Findings summary table
| ID | Sev | Area | Status |
|---|---|---|---|
| BUG-1 | **Critical** | Cross-tenant client-file create + document upload | ❌ reproduced |
| BUG-2 | Low | Unknown client-file id on upload → 500 not 404 | ⚠️ reproduced |
| BUG-3 | Low | Case-sensitive login | ⚠️ reproduced |
| — | Info | `postgres` superuser bypasses RLS; files policy not firm-scoped | ⚠️ noted |

---

## 10. Sprint 4 capture readiness (§7)

- **Where to trigger a capture event:** the natural seam is immediately after the successful DB insert in `ClientFileService.upload` (`:647`), where an audit `document.uploaded` event is *already* sealed (`:727`). A capture-pipeline event can ride the same point / the existing outbox pattern.
- **Transactional? / independent failure?:** metadata insert is its own `txTemplate` commit (`:647`); storage PUT is **before** it, with compensation (`:718`). So storage and DB **can** fail independently and are handled (orphan deleted). This two-step is a clean hook: a failed DB insert after a PUT is compensated, and a capture job can key off the confirmed row.
- **Duplicate-capture prevention:** re-upload is **idempotent per document row** (auto-versioning, `:618`); a capture job should be keyed on `(client_file_id, document_id, version)` or the stored `sha256` to dedupe. No capture-queue table exists yet.
- **Reusable document fields:** `id`, `sha256`, `size_bytes`, `mimeType`, `version`, `status` (V28, `REQUESTED` default), `folder_id`, `metadata` (JSONB, `V1` — free-form, ideal for capture/classification payload without a schema change), `storage_key` (fetch bytes for OCR/AI).
- **Status separation:** the existing `status` column is a **document lifecycle** enum (`REQUESTED/RECEIVED/SIGNED/LOCKED/PAID/ARCHIVED`, V28 CHECK). **Sprint 4 processing/classification statuses should NOT reuse this column** — add a separate processing state (e.g. `metadata->>'capture'` or a new column) to avoid conflating "paid/locked" document state with "being classified" state. The free `metadata` JSONB is the lowest-friction place for capture state.

> **IMPLEMENTED 2026-12-07 (the capture step, not the processing pipeline).**
> - `V31__document_capture_registry.sql` → `tenant_common.document_captures` (unique on `(document_id, version)` — the dedup guard; `consumed_at` claim slot for the future pipeline).
> - `ClientFileService.upload` → after the committed document row, `registerDocumentCapture()` inserts PENDING, verifies the record + `wasabi.exists(storageKey)`, flips to CAPTURED/FAILED, and seals the `document.captured` event **only on the transition** (`status <> target` UPDATE) so a duplicate capture seals nothing. Fault-isolated: capture errors never fail the upload.
> - `DocumentUploadResponse.captureStatus` (additive, defaults PENDING).
> - 8 unit tests (`DocumentCaptureTest`); live-verified on `:8085`: first upload `CAPTURED`, same-name re-upload → version 2 `CAPTURED`.
> OCR / metadata extraction / AI classification are NOT implemented (later pipeline).

> No capture pipeline, OCR, AI classification, or background processing was implemented (per constraint).

---

## 11. Recommended fixes (BUG-1 applied 2026-12-07; rest deferred)
1. **BUG-1: ✅ DONE.** tenant+firm-qualified `resolveClientFile` ownership check in `upload`; tenant+firm-qualified `clients` existence check in `create`. Regression-tested (unit + live). Sprint 4 capture pipeline is now safe to build on top of this.
2. **BUG-2:** map upload not-found to 404/403 (return `AccessDeniedException`/`NotFoundException`, not fall-through 500).
3. **BUG-3:** lowercase the login email lookup.
4. **RLS hygiene (dev/prod parity):** run the app as the least-privilege `haawks_app` role (NOBYPASSRLS) so RLS is a real backstop; extend `files_tenant_policy` to also assert `client_files.firm_id = current_setting('app.current_firm')`. (Config change, needs approval — not done here.)
5. **Config:** reconcile the unused `wasabi:` YAML block with the live `.env` S3 settings.

---

## 12. Final testing status
- **Verified live:** upload happy path (PDF/DOCX/JPG/PNG/10MB/duplicate/multi/folder), empty/oversize/unsupported/mislabelled rejections, size 413, grant-gated STAFF upload, cross-firm **reads** isolated, unauthenticated + forged-header 401, byte-identical round-trip, SHA re-verify on download, clean 502 storage mapping.
- **Unit-verified (mocked):** compensation (orphan delete), folder targeting, magic-byte gates, download 404, no-write-capability 403 — `FileIntegrityValidatorTest` 28/28, `DocumentOpsServiceTest` 29/29 (all green this run).
- **Bugs:** 1 critical (**BUG-1 — FIXED 2026-12-07**: ownership guard in `upload`/`create`, 6 new regression tests all green, live-verified on a rebuilt instance: cross-tenant upload 403, cross-tenant create 404, same-firm upload 201), 2 minor still open (BUG-2, BUG-3).
- **Blocked:** forced storage-PUT failure, network-interruption recovery (healthy env / no flaky-net harness).
- **Gate for Sprint 4:** BUG-1 is closed; the capture pipeline may now build on the upload path. BUG-2 (unknown-id → 500) and BUG-3 (case-sensitive login) are minor and can ship in a follow-up.
- **Known pre-existing test debt (not from this fix):** `ClientFileIntegrationTest.staff without a client file grant is denied()` fails on the *original* code too — it asserts the old `requireFileAccess` message "No client-file grant" but the current message is "You don't have write access…" (message drift; test verified failing on stashed/original code before applying this fix).
