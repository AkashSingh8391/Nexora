# Phase 1 — General Inbox Upload · TODO / Follow-ups

**Date:** 2026-12-08

## Done in this task (write-path scope)

- [x] V32 migration: `files.client_file_id` + `document_captures.client_file_id`
      nullable; `files_tenant_policy` widened for NULL-cfid rows. Applied live.
- [x] `ClientFileService.uploadInbox(file, folderId?)` — optional **firm-level
      inbox folder** supported; foreign / client-file-scoped folder rejected
      before any storage write.
- [x] `POST /api/v1/inbox/upload` — tenant + firm from JWT only.
- [x] `DocumentUploadResponse.clientFileId` nullable (backend + frontend).
- [x] Capture event omits `clientFileId` for inbox uploads.
- [x] Unit tests: 12 inbox + 8 capture-regression, green.
- [x] Frontend `uploadInbox()` in `files.ts`; General Upload in
      `FirmDashboard` + `FirmMedia` no longer require a client file; per-file
      progress + capture status; processing note (not a live listing).
- [x] Mode B preserved in `FilesPage.tsx` (unchanged) and re-verified live.
- [x] Four reports generated with real execution evidence.

## Explicitly deferred (out of write-path scope — separate task)

- [ ] `GET /api/v1/inbox` — inbox read / listing API.
- [ ] Live unfiled-documents listing UI (the "tray" that shows inbox docs
      awaiting classification/filing).
- [ ] Review Queue.
- [ ] Automatic filing (auto-matching a classified document into a client file
      without human sign-off).
- [ ] Document lifecycle status changes.

## Follow-ups worth scheduling

- [ ] **Wasabi bucket verification.** The S3/Wasabi client tooling was not on
      this host, so inbox objects were evidenced indirectly (§3.4 of the
      execution report). Confirm the `tenant/firm/inbox/…` objects exist in the
      bucket when the CLI is available.
- [ ] **Optional inbox folder — UI.** The backend now accepts `folderId`, but
      the General Upload modal only offers the flat tray (no firm-folder picker
      yet). If firm-level inbox folders are a real user need, wire a folder
      picker into `SelectFilesModal` for the inbox destination.
- [ ] **EvidenceExportService** still reads legacy `client_parties` (carried
      from an earlier phase, tracked in project memory). Unrelated to this
      change but flagged in case the inbox flow is extended into exports.
- [ ] **Kafka capture-service uuid-binding defect** (parked from a prior task)
      + live DLQ proof. Independent of Phase 1 write-path.

## Not modified (per strict development rules)

- identity-service — untouched.
- OCR / metadata extraction / classification / client matching — untouched.
- Remote PostgreSQL config and unrelated services — untouched.
- No cross-tenant or cross-firm data was written during testing.

## Test-fixture cleanup (optional)

The live tests created these rows under the shared E2E fixture firm
`owner@nexora.test` (tenant `b8da…`, firm `511d…`) — disposable, but if you
want the shared DB tidy:

- `files` / `file_versions` / `document_captures` rows with
  `original_name LIKE 'ph1-inbox-%'`, `'ph1-modeb-%'`, `'ph1-spoof-%'`.
- The disposable PENDING firm + user `ph1inbox-f8494afc@verify-onb.test`
  (tenant `804aa7f0-…`, firm `caf8b71a-…`) created during the active-account
  negative test.

These are test artifacts on a shared dev DB; clean up only with explicit
approval.
