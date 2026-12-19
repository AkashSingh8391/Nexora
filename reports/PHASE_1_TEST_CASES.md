# Phase 1 — General Inbox Upload · Test Cases

**Date:** 2026-12-08
**Scope:** Write-path only. Covers the new `uploadInbox(file, folderId?)` path,
the pre-existing Mode-B client-file path, and the security invariants.

---

## A. Unit tests — `ClientFileInboxUploadTest` (pure MockK, no DB)

10 pre-existing + 2 new folder-path tests = **12 tests**.

| # | Test | Asserts |
|---|---|---|
| A1 | `inbox upload writes a client-less files row under a tenant+firm+inbox storage key` | `files.client_file_id` NULL, `folder_id` NULL, storage key `tenant/firm/inbox/…`, version 1, SHA-256 64 chars, response `clientFileId = null`. |
| A2 | `inbox capture registers with null client file and upload source inbox` | capture INSERT binds `cfid = ''` (→ NULL via CASE idiom), `cid = ''`, and the SQL contains the `'inbox'` source literal. |
| A3 | `the inbox capture event omits clientFileId from the outbox payload` | outbox `DOCUMENT_CAPTURED` payload has **no** `clientFileId` key. |
| A4 | `a client-file upload's capture event still carries clientFileId (regression)` | Mode-B upload path still puts `clientFileId` into the outbox payload. |
| A5 | `empty file is rejected before any storage write` | 400-equivalent; no Wasabi PUT, no DB write. |
| A6 | `oversized inbox upload is rejected with the configured cap` | 413-equivalent; no storage write. |
| A7 | `unsupported inbox upload type is rejected before storage` | magic-byte/extension gate rejects a `.pdf` with HTML content. |
| A8 | `deactivated accounts are denied even with the capability` | active-account check throws `AccessDeniedException` before storage. |
| A9 | `a caller without client_file_write is denied` | permission check throws `AccessDeniedException`. |
| A10 | `re-uploading the same inbox name versions the inbox row, not a client document` | in-box re-upload becomes version 2 of the existing inbox document row. |
| **A11** | **`an inbox upload into a firm-level inbox folder stores under that folder`** *(new)* | `files.folder_id` = the chosen folder; storage key `tenant/firm/inbox/<folderId>/…`; the folder lookup is validated as firm-level (`client_file_id IS NULL`, caller's own tenant+firm). |
| **A12** | **`an inbox upload into a foreign or client-file-scoped folder is rejected before storage`** *(new)* | a folder id that doesn't resolve to a live firm-level folder in the caller's tenant+firm → `NotFoundException`, no Wasabi PUT, no DB write. |

## B. Regression suite — `DocumentCaptureTest`

8 tests, unchanged behaviour for the pre-existing capture workflow. One assertion
was updated for the new String-binding contract:

- L262: `p["cfid"]` is now asserted as the **text** `fileId` (the `:cfid`
  parameter binds a String since inbox uploads pass `""`).

## C. Live integration (public API, real shared DB + Wasabi)

Run against the seeded E2E fixture firm `owner@nexora.test`
(tenant `b8daa2b1-…`, firm `511d555c-…`, ACTIVE FIRM_ADMIN).

| # | Case | Expected | Observed |
|---|---|---|---|
| C1 | `POST /api/v1/inbox/upload` — PDF/DOCX/XLSX/JPG/PNG | 201, `clientFileId: null`, `captureStatus: "CAPTURED"` | ✅ 5/5 |
| C2 | DB row for each inbox doc | `files.client_file_id IS NULL`, `folder_id IS NULL`, `tenant_id`/`firm_id` = caller's, storage key `…/inbox/…` | ✅ all 5 |
| C3 | Capture row for each inbox doc | `client_file_id IS NULL`, `upload_source = 'inbox'`, status `CAPTURED` | ✅ all 5 |
| C4 | Mode-B `POST /client-files/{cfid}/upload` (no folder) | 201, `clientFileId` = the cfid, `upload_source = 'client_file_upload'` | ✅ |
| C5 | Mode-B into a nested folder (`folderId` form field) | 201, `files.folder_id` = the folder, storage key under `tenant/firm/cfid/…` | ✅ |
| C6 | Empty file (inbox) | 400 before storage | ✅ |
| C7 | Unsupported type `.html` (inbox) | 400 before storage | ✅ |
| C8 | Cross-tenant Mode-B (owner uploads into a client file of tenant `1e95…`) | 403 "Client file not found" | ✅ |
| C9 | Spoofed `X-Tenant-Id`/`X-Firm-Id` headers on inbox upload | ignored; row lands under the caller's **own** tenant/firm; 0 rows in the forged tenant | ✅ |
| C10 | PENDING (deactivated) account attempts inbox upload | 403 "Account is deactivated" | ✅ |

## D. Frontend — `clients/web` (vitest)

14 files / 77 tests — unchanged, all passing after the `uploadInbox()` integration
and the General Upload modal changes.

| # | What's verified |
|---|---|
| D1 | `files.ts` `uploadInbox` hits `POST /api/v1/inbox/upload` with the Bearer token; progress callback wired. |
| D2 | `DocumentUploadResponse.clientFileId` is `string \| null` (TypeScript compiles clean). |
| D3 | `FirmDashboard` / `FirmMedia` General Upload no longer requires a client file; sequential per-file progress + capture status rendered through `SelectFilesModal`'s controlled steps. |
| D4 | `FilesPage` (Mode B) unchanged — client-file + folder still drive the destination. |
