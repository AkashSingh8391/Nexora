# Client Database Audit & Fix — Final Report

**Date:** 2026-12-10 · **Branch:** `Sprint_4` (uncommitted, no commits made)
**Scope:** Client Management / Client Database / Client Profile ONLY, per the task
constraints — no OCR, document extraction/matching, classification, or Review Queue
work was touched. All fixes follow the MVP PRD; no DB migration was required;
existing records were preserved (verified, §9.5); tenant/firm isolation and RBAC
enforced (verified live, §9.6–9.7).

---

## 1. Existing database structure (as found — actual live PostgreSQL)

The client domain lives in the shared remote database
(`201.18.201.83:5432/nexora`), schema `tenant_common`. Client CRUD is JDBC-based
(`NamedParameterJdbcTemplate`); `domain/Client.kt` is only a Hibernate
schema-validation mirror.

### 1.1 `tenant_common.clients` (V21; RLS hardened in V24/V25)

| Column | Type | Constraint |
|---|---|---|
| id | uuid | PK |
| tenant_id | uuid | NOT NULL — RLS policy key |
| firm_id | uuid | NOT NULL |
| name | varchar(255) | NOT NULL |
| client_type | varchar(50) | NOT NULL, default `LIMITED_COMPANY` |
| emails | text[] | NOT NULL, default `{}` |
| phone | varchar(30) | |
| address_line1 | varchar(255) | |
| city | varchar(100) | |
| postcode | varchar(20) | |
| country | varchar(2) | default `GB` |
| notes | varchar(255) | |
| status | varchar(50) | NOT NULL, default `ACTIVE` (ACTIVE/INACTIVE/ARCHIVED) |
| metadata | jsonb | default `{}` (carries `previous_status` on archive/restore) |
| created_by | uuid | |
| created_at / updated_at | timestamptz | NOT NULL, default `now()` |
| deleted_at | timestamptz | soft-delete marker |

Isolation & uniqueness:
- **RLS `client_tenant_isolation`** (V25 text compare, fail-closed):
  `USING (tenant_id::text = current_setting('app.current_tenant', true)) WITH CHECK (same)`.
- **`idx_clients_firm_name`** partial unique index `(firm_id, name) WHERE deleted_at IS NULL`
  (case-SENSITIVE); app code enforces case-INsensitive uniqueness separately → 409.
- Firm-level listing is additionally enforced in SQL
  (`c.tenant_id = :tid AND c.firm_id = :fid`), because the RLS policy keys on
  tenant only (a multi-firm tenant would otherwise list every firm's clients).

Data profile at audit time: **45 live clients** (all ACTIVE; `created_by`
populated on 36/45 — older rows predate the column's use), type distribution
`LIMITED_COMPANY 34 / INDIVIDUAL 8 / PARTNERSHIP 1 / SOLE_TRADER 1 / TRADER 1`,
0 case-collisions on the unique index. 74 `client_files`; 9 legacy `client_parties`
rows remain (no longer read by any client-service code — `EvidenceExportService`
and all client APIs use `clients`).

### 1.2 `tenant_common.client_files` + `tenant_common.folders`

- One dedicated file per client: `idx_client_files_dedicated (tenant_id,
  client_id, matter_ref) WHERE matter_ref='DEFAULT' AND deleted_at IS NULL`.
  Created atomically inside the client-create transaction.
- Standard folder structure seeded per new file: `Accounts`, `Documents`,
  `Reports` + nested `Documents/Invoices` (4 folders).

### 1.3 Supporting / out-of-scope tables

- `client_parties` — legacy V21-era table (utr/crn era); **write-frozen, read by
  nobody in the client path** (verified: `EvidenceExportService` now reads
  `clients`). Preserved untouched per "preserve existing records".
- `audit_events` — tamper-evident hash chain (`chain_seq` + `event_hash`); the
  client activity feed (`GET /clients/{id}/activities`) is a read-only
  projection over it. 7 tracked client-lifecycle actions.
- `client_file_grants` / `work_group_members` — object-level access (MVP §405/§406):
  staff/partners reach a client through a grant on its dedicated file;
  FIRM_ADMIN/ADMIN carry `*` (bypass).
- `bulk_imports` / `bulk_import_items` + `flyway_connector_service_history`
  — belong to the **separate connector service** (0 live rows); not part of this
  app's client domain.

---

## 2. Field inventory & ownership

| Field | Table / Column | Type | Data source | Who creates | Who updates | Editable | Visible | Class |
|---|---|---|---|---|---|---|---|---|
| Client Name | clients.name | varchar(255) | form (firm user) | firm admin/partner (clients:write) | firm admin/partner | ✅ | ✅ | Firm-managed |
| Client Type | clients.client_type | varchar(50) | form (firm user) | same | same; legacy values preserved | ✅ | ✅ | Firm-managed |
| Emails | clients.emails | text[] | form | same | same | ✅ | ✅ | Firm-managed |
| Phone | clients.phone | varchar(30) | form | same | same | ✅ | ✅ | Firm-managed |
| Address (line1/city/postcode/country) | clients.address_* | varchars | form | same | same | ✅ | ✅ | Firm-managed |
| Notes | clients.notes | varchar(255) | form | same | same (omitted ⇒ preserved; blank ⇒ cleared) | ✅ | ✅ (fixed, §3) | Firm-managed |
| Record Status | clients.status | varchar(50) | system lifecycle (admin action) | system (`ACTIVE`) | firm admin via /status, /archive, /restore | via API only | ✅ | System-generated |
| Internal Client ID | clients.id | uuid | system | system | — | ❌ | ✅ (profile "Record details") | System-generated |
| Client File ID | client_files.id | uuid | system | system (auto, same tx as client) | — | ❌ | ✅ | System-generated |
| Creation Date | clients.created_at | timestamptz | DB default | system | — | ❌ | ✅ | System-generated |
| Created By | clients.created_by | uuid | acting-user JWT | system | — | ❌ | ✅ (fixed, §3) | System-generated |
| Last Updated | clients.updated_at | timestamptz | DB trigger/UPDATE | system | system | ❌ | ✅ | System-generated |
| Standard folders | folders (4 rows) | — | system seed | system | firm users (drive ops) | via drive | ✅ | System-generated |
| Onboarding checklist | — | — | n/a | n/a | n/a | n/a | n/a | **Not a column** — client-file + folder seeding *is* the onboarding artifact; nothing to add |
| Xero Contact ID | — | — | n/a | n/a | n/a | n/a | n/a | **Not in this repo** — see §7 |

**Decision (per task: "do not introduce unnecessary fields"): no new columns
were added.** Every PRD-required field the profile must show already exists.
The defects found were *wiring* defects, not schema defects (§3). No
migration was written (V33 does not exist on purpose).

---

## 3. Defects found (section 6 audit) & minimal fixes (section 7)

No DB changes. All fixes are app/frontend, minimal and surgical.

### 3.1 `update()` rejected 9 legacy-type clients (INDIVIDUAL/TRADER) — **fixed**
`ClientService.update` validated the *new* type against the PRD set even when the
request didn't touch `clientType`, so any field-only edit to a migrated legacy
client 400'd with "Invalid client type". Now legacy-safe: the PRD validation
applies only when `request.clientType != null`; a legacy value the request
didn't send is preserved (and *can* be normalized to a valid PRD type).

### 3.2 `notes` was write-once and invisible — **fixed**
`create()` wrote `notes`, but `update()` had no `notes` parameter, no
`ClientResponse.notes` field, no UI — so notes could never be read back, edited
or cleared. Added:
- `UpdateClientRequest.notes` (max 255) with ownership semantics: **omitted ⇒
  preserved, blank ⇒ cleared** ("do not silently overwrite firm-managed
  information" — a partial update can never wipe notes; audit before/after maps
  now include notes).
- `ClientResponse.notes` + `createdBy` surfaced on every read path (list, get,
  update-re-read) via one new shared `readClientResponse()` helper.

### 3.3 `sortBy=clientType` silently fell back to `created_at` — **fixed**
The documented `clientType` value wasn't in the `when` map (only
lowercase/camelCase variants were). All documented sort values now map to real
columns; verified by a new unit test that captures the generated SQL.

### 3.4 Client-detail status activity summary read the wrong audit keys — **fixed**
Frontend `activitySummary` read `status`/`newStatus`; the audit chain stores
`from`/`to`. Now renders `INACTIVE → ARCHIVED` correctly.

### 3.5 Edit panel couldn't represent legacy types; labels missing — **fixed**
- `EditClientPanel`: a legacy type in `c.clientType` is kept selectable
  (`CLIENT_TYPES` + the current value), and an unchanged type is **omitted**
  from the PUT body so a legacy value is never re-submitted (avoids 3.1); notes
  field added.
- `clientTypeLabel`: added `INDIVIDUAL → "Individual"`, `TRADER → "Trader"`.
- `ClientDetail` facts panel: Notes row; new **"Record details (generated by
  the system)"** panel — Client ID, Client file ID, Created (+ creator), Status,
  Last updated — separating firm-managed from system-generated data (§4).

### 3.6 Backend/frontend consistency
API and frontend now agree on the field set (`notes`, `createdBy`), the two
client-creation paths both end in the same record (manual = the only path in
this repo; see §7), and permission gates are unchanged and live-verified (§9).

---

## 4. Client Profile visibility (section 4 of the task)

- **Firm-managed fields** (name, type, emails, phone, address, notes, status):
  editable on the profile by holders of `clients:write` (PARTNER) / `*`
  (FIRM_ADMIN, ADMIN). STAFF/ACCOUNTANT/READ_ONLY cannot edit the profile;
  STAFF never sees the firm catalog at all (§9 RBAC leg).
- **System-generated fields** (Client ID, Client File ID, Created, Created By,
  Last Updated, Status state machine, seeded folders): **read-only, displayed
  with their source** — rendered in a distinct "Record details (generated by the
  system)" panel so users can tell which data the firm owns vs. what the system
  produced. The system never overwrites firm-managed fields; status is only ever
  touched by the lifecycle APIs (admin `clients:manage`).
- **Audit history**: every create / field-update / status-change / archive /
  restore / staff-assignment is sealed into the tamper-evident hash chain and
  shown on the client's activity timeline (chain_seq + event_hash exposed for
  verification).

---

## 5. Creation paths (section 5 of the task)

- **Path A — manual:** implemented, verified end-to-end live (§9): form →
  `POST /clients` → client row + dedicated `DEFAULT` file + 4 standard folders
  in one transaction; 409 on case-insensitive duplicate name; audit event
  `client.created`.
- **Path B — connected Xero contacts:** **not implemented in this
  repository.** There is no Xero/connector service, no `xero_contact_id`
  column, and no connector drain queue here (`bulk_imports`/
  `flyway_connector_service_history` belong to the separate connector service;
  0 live rows). Per "do not assume any field exists without checking the actual
  database", I did **not** add speculative connector columns. If Xero contact
  sync ships in the connector service, the natural seam is: create via Path A
  with the Xero reference carried in `metadata` (jsonb, existing) or a future
  `external_contact_id` column + a dedicated index, and a "Created from: Xero
  Contact #id" line in the Record-details panel. Reported here as an external
  dependency, not invented.

---

## 6. Changes made (file list)

Backend (`services/core-app`):
- `dto/ClientDto.kt` — `notes` on create/update (Size 255, "at least one field"
  guard updated); `ClientResponse.notes` + `.createdBy`.
- `service/ClientService.kt` — legacy-safe type validation in `update()`; notes
  ownership semantics (preserve/replace/clear) wired into the UPDATE + audit
  before/after; shared `readClientResponse()` used by `update()` re-read and
  `getById()`; `list()` row mapper + sort map (`clientType`, `type`, …).

Frontend (`clients/web`):
- `lib/api/clients.ts` — `notes?` / `createdBy?` on `Client`; `ClientType |
  string` tolerance; doc notes on omitted-vs-cleared semantics.
- `features/workspace/ClientDetail.tsx` — Notes row, Record-details panel,
  EditClientPanel notes + legacy-type handling, activity summary `from→to`.
- (no changes to any OCR / matcher / classification / review-queue UI.)

Verification:
- `scripts/client-audit-live-verify.sh` (**new**) — 42-assertion live run over
  the 10 task test areas, scoped to fresh isolated tenants.
- Unit tests: `ClientUpdateServiceTest` (+4 legacy/notes regressions),
  `ClientListingServiceTest` (+2 sort-mapping tests).

---

## 7. Test results (all real, nothing fabricated)

### 7.1 Unit (core-app full suite)
**160 tests, 0 failures, 0 skipped.** Client-area classes all green:
ClientUpdateServiceTest 21, ClientListingServiceTest 10, ClientServiceTest 11,
plus recycle-bin / activity / assignment suites.

### 7.2 Frontend
`tsc --noEmit` clean; **vitest 29/29** across the 6 touched feature files
(ClientDetail, FirmClients, RecycleBin, AddClientModal, files pages, inbox).

### 7.3 Live verification — `scripts/client-audit-live-verify.sh` (fresh isolated tenants)
**42 passed, 0 failed, 0 skipped.** Per task test area:

| # | Area | Live result |
|---|---|---|
| 1 | Manual creation (name/emails/type → record + file) | ✅ 201; row + dedicated file + notes echoed |
| 2 | Persistence | ✅ DB row matches the request (name/type/emails/notes) |
| 3 | Update (partial preserves omitted fields; notes semantics) | ✅ phone-only PUT preserved notes; replace + explicit-clear verified; 300-char notes → 400 |
| 4 | System-generated values | ✅ id, clientFileId, createdAt, createdBy all present in responses |
| 5 | Auto client-file + folders | ✅ exactly 1 `DEFAULT` file; 4 standard folders |
| 6 | Listing / profile | ✅ sortBy=clientType order; search; type filter; GET /clients/{id} |
| 7 | Tenant + firm isolation | ✅ foreign tenant: GET 404 (no existence leak), list 0, PUT 404 |
| 8 | RBAC | ✅ anonymous 401; STAFF list/create 403; STAFF /my-clients 200 (own grants only) |
| 9 | Existing-data preservation | ✅ legacy INDIVIDUAL/TRADER count unchanged (9) |
| 10 | Audit history | ✅ created/updated/status_changed/archived/restored all sealed in chain |
| — | Uniqueness + lifecycle extras | ✅ case-insensitive duplicate 409; archive hides from normal listing; `archived=true` shows it; restore works |

Run 1 had 4 spurious failures traced to a bug **in the verification script's
JSON extractor** (`process.stdout.write(1)` throws on a number; the original
`||''` version silently blanked every numeric extraction) — the app responses
were correct (proven by direct probes). Fixed the script (string-coerced
extractor + `filter().length`), reran: 42/42.
**Xero visibility test: skipped — no Xero/connector integration exists in this
repo** (§5 Path B), reported rather than faked.

### 7.4 Operational notes & caveats
- **Shared P1 infra:** mid-run, the remote PG had a transient
  `NoRouteToHostException` window (~13:22–13:23 UTC+5:30) that left
  core-app's **single-connection Hikari pool** stuck; one `addMember` request
  hung and was killed; core-app was restarted (pool recovered). All requests in
  the verify script now carry `-m 30` timeouts so infra blips fail fast
  instead of hanging. Consider a pool size > 1 for core-app on the shared P1
  (out of scope for the client phase, flagging only).
- The verify script created 3 throwaway tenants + firms under
  `@verify-cl.test` emails in the shared DB (`audit-*`, `audit2-*`, `staff-*`,
  probe/repro tenants) — isolated, no shared team data touched. Legacy counts
  (§9) confirmed the pre-existing 45-client population was untouched.
- **Deferred (week-4, not this phase):** `scripts/week4-live-e2e.sh`
  `AUTOFILE_ON` unbound-variable bug + auto-file ON leg + week-4 §6/§7/§10.
  Not started — the task says do not begin the next phase until this one is
  verified; this phase is now verified.
