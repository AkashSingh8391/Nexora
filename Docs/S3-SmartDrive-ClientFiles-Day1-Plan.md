# Sprint 3 — Smart Drive + Client Files · Day 1 (Planning + Technical Finalization)

Reference: 55-Day Plan S3 (Days 11–15, UPDATED scope), PRD §4(F2–F3), §6.7, §7.1–7.5, §7.4, §8, §10.

**Outcome this sprint (what becomes usable):** staff manage client documents through a
structured Smart Drive; share files externally through controlled links; recover prior
versions or deleted items without risk to retained records.

---

## 1. Gap analysis — what exists vs. what S3 builds

**Already in the DB (V1–V2, no migration needed for the base model):**
- `tenant_common.client_files`, `folders`, `files` (incl. `version`, `is_latest`, `sha256`,
  `storage_key`, `storage_backend`), `file_versions`, `share_links` (token, password_hash,
  expires_at, max_downloads, revoked_at), `client_parties`, `deletion_log` (V2, hash-chained).

**Already built (S2/S3-backend head start):**
- `ClientFileService` (list w/ grant + status gating), `ClientFileGrantService` (object-level
  grants, §405/§407), `WorkGroupService`, `TeamService` (roles incl. STAFF/PARTNER/…).
- Permission vocabulary in `RBACService.Permissions` incl. `share_link:create`,
  `share_link:manage`, `client_file:read/write/preview/download/export`.

**NOT built yet (this sprint's work):**
| Area | Missing |
|------|---------|
| Folders | service + tree ops + auto template structure (§7.2) |
| Documents/files | upload/download service, `files`+`file_versions` CRUD, move/rename/copy/duplicate (§7.4) |
| Versioning | auto-version-on-change, view/restore prior (§7.4, §8) |
| Recycle bin | delete→bin, restore, retention-aware delete protection, recovery window (§7.4, §8) |
| Storage | `ObjectStorageService` abstraction + S3/MinIO adapter; presigned upload flow (§7) |
| Share links | generate/revoke, expiry/password/max-downloads, Shared-Links view, access analytics (§10) |
| Watermark | per-viewer dynamic watermark on shared-link / client-exchange viewing (§10) |
| File status | document-status strip projection on client file (§7) |
| Capture log | firm-visible capture log + review-queue entry (§7.5) |
| Frontend | `drive` + `files` features are empty stubs (FilesPage = 23 lines) |

**Schema add-on this sprint (one migration, `V11`):** `share_link_access` (who/when/count,
anonymous-external label, preview-bot flag), and a firm-level settings column for share-link
policy (max expiry, watermark on/off, recycle-bin recovery window). Nothing else changes.

---

## 2. Hard dependency / blocker (raise now, per 5-day procedure Day-1 rule)

**Object storage is down.** `.env` → `S3_ENDPOINT=http://localhost:9000` (MinIO), and
`curl localhost:9000/minio/health/live` → unreachable; no service code references S3 yet.
Until MinIO (or LocalStack) is up, upload/download/share-link cannot be proven live.

- Option A: `docker compose up` the P1 `localstack`/`minio` service and bucket
  `nexora-smart-drive`.
- Option B: point `S3_*` at a dev S3 endpoint the team already has.
- Fallback for Day 2–3: build against an `ObjectStorageService` interface + a local
  filesystem adapter so the service layer + API + tests proceed without MinIO, then swap the
  adapter. *(Recommended — keeps the critical path moving.)*

---

## 3. Technical breakdown / story tasks (Day 2–5)

**Day 2 — Storage abstraction + File/Folder services (backend)**
1. `storage/ObjectStorageService` interface + `S3LocalAdapter` (MinIO/LocalStack) + `LocalFsAdapter` (dev/test).
2. `FileService` — upload (stream → storage → `files` row, `sha256`), download (presigned or proxied),
   move/rename/copy/duplicate (all audit-logged with prior state, retention/hold-aware).
3. `FolderService` — create/rename/reorder folders + sub-folders; auto template structure (§7.2).
4. Presigned-put upload flow + multi-file with per-file progress.

**Day 3 — Versioning + Recycle bin + Share links (backend)**
5. Auto version history on every change; `file_versions` view/restore; recycle bin
   (soft-delete to `deleted_at` + `deletion_log` chain), restore to original/chosen location,
   configurable recovery window, retention-aware delete refusal; explicit permanent purge is
   available immediately unless an active retention hold blocks it.
6. `ShareLinkService` — generate/revoke token links, view/download permission, expiry +
   optional password + max-downloads, `share_link_access` analytics, external view/save
   without account. Per-viewer watermark hook (policy-gated).
7. `V11` migration: `share_link_access`, firm settings columns.

**Day 4 — Frontend (Smart Drive UI) + integration**
8. `drive` feature: client → client-file → folder tree → document list; upload/download;
   empty/error/loading states.
9. Share-link + version/recycle-bin UI; document-status strip; capture log view (§7.5).
10. Wire to the six test role accounts (owner can manage; STAFF sees only granted files).

**Day 5 — Internal QA + staging + demo**
11. `scripts/week3-smartdrive-e2e.sh` (new) mirroring the existing E2E pattern: create
    client file → upload (via storage adapter) → version → share link (access log) →
    delete → recycle bin → restore → retention-protected delete refused → RBAC (staff 403/404
    on ungranted). Live against :8080/:8082.
12. Fix criticals, deploy staging, demo the end-to-end flow.

---

## 4. Acceptance criteria (sprint close)

- [ ] Staff create a client file + folder tree; upload a document; see it in the document list.
- [ ] Download and in-app preview (PDF/Office/images) show provenance + version + activity.
- [ ] Re-uploading creates a new version; prior version view/restore works.
- [ ] Delete → recycle bin; restore returns the item; retention-protected items refuse delete with a clear message.
- [ ] Share link: create (view/download, expiry, optional password, max downloads) → external save without account; revocation stops access; access analytics recorded; watermark on shared view when policy set.
- [ ] STAFF sees only granted files (0 until admin grants); FIRM_ADMIN sees all; all ops audit-sealed.
- [ ] E2E green live; no cross-firm data leak (RLS enforced).

---

## 5. Open decisions (need client / team input)

1. **Storage backend for dev** — MinIO (docker) vs LocalStack vs a real S3 dev bucket?
2. **Retention classes** — S3 needs *some* retention to refuse deletes; the full retention
   taxonomy/§8 disposal flow is Sprint 10. Confirm: use a minimal `RETENTION_7YR` default now
   so delete-protection is testable, or stub it?
3. **Watermark policy default** — on or off by default for shared-link views?
4. **Figma** — is there an approved Smart Drive / share-link / version / recycle-bin Figma,
   or do we build against the existing `drive`/`files` stubs + the plan's state list?
