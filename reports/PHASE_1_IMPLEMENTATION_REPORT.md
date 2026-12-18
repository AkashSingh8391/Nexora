# Phase 1 — General Inbox Upload · Implementation Report

**Date:** 2026-12-08
**Scope:** Write-path only (per instruction). The inbox read/listing API
(`GET /api/v1/inbox`) and the live unfiled-documents listing are **deferred to a
separate task** and are not implemented here.

---

## 1. What was implemented

General firm inbox upload ("Mode A"): a document can now be uploaded **without a
client file**. It lands as firm-owned storage with `client_file_id = NULL` and
`upload_source = 'inbox'`, then enters the document-capture pipeline, which later
classifies and client-matches it. The pre-existing client-file upload ("Mode B")
is unchanged and continues to work.

No fake client or client file is ever created for inbox documents.

### Backend — `services/core-app`

| Item | Change |
|---|---|
| **V32 migration** | `db/migration/V32__general_inbox_upload.sql`. Makes `files.client_file_id` and `document_captures.client_file_id` nullable, and widens the `files_tenant_policy` RLS policy so a NULL-client-file row is visible only when the row's `tenant_id` matches the GUC-scoped tenant (and the folder, when set, still resolves within the tenant). |
| **`ClientFileService.uploadInbox(file, folderId?)`** | New method. Reuses the existing validation, SHA-256 hashing, magic-byte/extension/MIME integrity gate, size gate, Wasabi PUT, `files`+`file_versions` insert (with compensation), audit, and capture-registration workflow. Tenant + firm are derived **exclusively** from the authenticated JWT context (`TenantContext`), never from request input. Storage key is `tenant/firm/inbox/<documentId>-<name>`, or `tenant/firm/inbox/<folderId>/<documentId>-<name>` when an optional **firm-level inbox folder** (`client_file_id IS NULL` in the caller's own tenant+firm) is supplied; a foreign or client-file-scoped folder id is rejected before any storage write. |
| **`InboxController`** | `POST /api/v1/inbox/upload` (`ClientFilesController.kt` file). Annotated `@RequirePermission("client_file:write")`; accepts only the `file` multipart part — no client/folder/tenant/firm fields to spoof. |
| **`DocumentUploadResponse.clientFileId`** | Now `String?` (nullable) in `ClientFileDto.kt` and in the frontend `files.ts` mirror. |
| **`registerDocumentCapture` / `enqueueCapturedEvent`** | Signature widened to `clientFileId: UUID?`. For inbox uploads the `clientFileId` is **omitted** from the outbox `DOCUMENT_CAPTURED` event payload (the shared `DocumentCapturedEvent` already treats an absent `clientFileId` as null on the wire, signalling "run client matching"). Client-file uploads still carry it. |

### Frontend — `clients/web`

| Item | Change |
|---|---|
| `lib/api/files.ts` | Added `uploadInbox(file, onProgress?)` → `POST /api/v1/inbox/upload` via `authClient` (Bearer token; tenant/firm from JWT). `DocumentUploadResponse.clientFileId: string \| null`. |
| `FirmDashboard.tsx` | Removed the mandatory client-file selection from the General Upload CTA. The dashboard "Upload" now calls `filesApi.uploadInbox` sequentially, shows per-file progress and capture status, and a completion note. |
| `FirmMedia.tsx` | Same: General Upload no longer requires a client file; uploads into the General Inbox Tray with per-file progress. |
| `SelectFilesModal.tsx` | Added optional `fileProgress` and `completeNote` to the controlled upload state; shows per-file "NN%" while uploading and the processing note on completion. |
| `FilesPage.tsx` | **Unchanged** — Mode B (upload from within a specific client file) is preserved. |

---

## 2. Acceptance conditions — how each is satisfied

| Condition (verbatim) | Where satisfied |
|---|---|
| "Inbox documents must have `client_file_id = NULL`." | V32 nullable column + `uploadInbox` inserts `cfid = null`. Verified live: all 5 inbox rows have `client_file_id` NULL. |
| "`upload_source = 'inbox'`." | `uploadInbox` passes `uploadSource = "inbox"` to capture registration. Verified live: inbox capture rows = `upload_source='inbox'`. |
| "Never create a fake client or Client File." | `uploadInbox` takes no client id and creates no `client_files`/`client_parties` row; it stores with a NULL `client_file_id`. |
| "Capture event must omit `clientFileId` for inbox uploads." | `enqueueCapturedEvent` omits the key when `clientFileId` is null. Unit test: `the inbox capture event omits clientFileId from the outbox payload`. |
| "Existing client-file uploads must continue working." | Mode B path untouched; regression test + live Mode-B upload (with and without folder) returned 201. |
| "Tenant and firm IDs must come from JWT context, never frontend input." | `uploadInbox` reads only `TenantContext` (set by the JWT filter). The endpoint accepts no tenant/firm param. Live test: forged `X-Tenant-Id`/`X-Firm-Id` headers were ignored — the row landed under the caller's real tenant/firm, 0 rows in the forged tenant. |
| "Preserve existing validation, SHA-256, magic-byte checks, size limits, storage and capture behaviour." | `uploadInbox` reuses the same validators and the same capture/outbox flow; only the client-file scoping and storage-key prefix differ. |
| "Do not modify the document lifecycle statuses." | No lifecycle enum/status changes. Inbox rows register captures as PENDING → CAPTURED exactly as today. |
| "Do not implement Review Queue or automatic filing." | Not implemented (out of write-path scope). |
| "For the UI, show a clear message that uploaded documents are being processed and will appear in their Client File after classification and filing. Do not present this message as a live inbox listing." | `SelectFilesModal` `completeNote`: "Documents are being processed and will appear in their Client File after classification and filing." |

---

## 3. Security behaviour verified live

- **Cross-tenant client-file upload** (owner of tenant `b8da…` uploading into a
  client file that belongs to tenant `1e95…`): **403 "Client file not found"** —
  the tenant+firm-qualified `resolveClientFile` guard (the BUG-1 fix) holds.
- **Spoofed tenant/firm headers on inbox upload**: ignored; document stored under
  the caller's **own** JWT tenant/firm. **0** rows written into the forged tenant.
- **PENDING (deactivated) account**: all inbox uploads **403 "Account is deactivated"**
  — the live active-account fail-safe rejects before any storage write.

---

## 4. Out of scope / explicitly not done

- `GET /api/v1/inbox` (inbox read/listing) — **deferred** to a separate task.
- Live unfiled-documents listing — **deferred**.
- Review Queue and automatic filing — not part of this task.
- identity-service, OCR / metadata extraction / classification / client-matching
  — **not modified** (per strict development rules).

---

## 5. Migration compatibility

`V32` was applied to the shared database (flyway now at v32). Compatibility was
inspected read-only:

- `files.client_file_id` → nullable = YES
- `document_captures.client_file_id` → nullable = YES
- `files_tenant_policy` (USING and WITH CHECK) now reads:
  `tenant_id::text = current_setting('app.current_tenant', true)
   AND (client_file_id IS NULL OR EXISTS (client_files cf
       WHERE cf.id = files.client_file_id AND cf.tenant_id = files.tenant_id
         AND cf.firm_id = files.firm_id))
   AND (folder_id IS NULL OR EXISTS (folders_tenant_v f WHERE f.id = files.folder_id))`
- RLS remains enforced (`rowsecurity = t`) on `files`, `document_captures`, `client_files`.

The widening is safe: a NULL-client-file row is only visible within the caller's
own tenant, and when a client file *is* present it must still resolve within the
same tenant **and** firm (the BUG-1 guarantee is preserved). No existing
client-file row stops being visible; only NULL-cfid rows become representable.
