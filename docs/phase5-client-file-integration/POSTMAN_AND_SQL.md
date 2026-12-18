# Phase 5 — Client File Integration: Postman Examples & SQL Verification

Base URL: `http://localhost:8080` · Auth: `Authorization: Bearer <jwt>`
(JWT is verified by `AuthInterceptor`, which sets `X-User-ID` / `X-Tenant-ID` /
`X-Role-Permissions` request attributes; role `*` = FIRM_ADMIN.)

## Endpoints

| # | Method | Path | Permission | Notes |
|---|--------|------|-----------|-------|
| 1 | `GET` | `/api/v1/clients/{clientId}/file` | `client_file:read` + object grant | Self-heals missing dedicated file |
| 2 | `GET` | `/api/v1/client-files/{clientFileId}` | `client_file:read` + object grant | Now includes `folders[]` |

Both return `ClientFileResponse` with a new `folders: [{id,name,parentId,path,sortOrder}]` array.

---

## Postman

### 1) Get a client's dedicated file

```
GET {{base}}/api/v1/clients/550e8400-e29b-41d4-a716-446655440000/file
Authorization: Bearer {{firm_admin_jwt}}
```

200 (FIRM_ADMIN, or staff WITH a read grant on that file):
```json
{
  "id": "dddddddd-dddd-dddd-dddd-dddddddddddd",
  "clientId": "550e8400-e29b-41d4-a716-446655440000",
  "matterRef": "DEFAULT",
  "name": "Default File - Acme Ltd",
  "description": "Auto-created client file for Acme Ltd",
  "classification": null,
  "tags": [],
  "createdAt": "2026-11-30T09:15:00Z",
  "folders": [
    { "id": "11111111-0000-0000-0000-000000000001", "name": "Documents", "parentId": null, "path": "Documents", "sortOrder": 0 }
  ]
}
```

404 — client id unknown in this tenant+firm (incl. cross-tenant id, invalid id):
```json
{ "error": "NOT_FOUND", "message": "Client not found: <id>" }
```

403 — staff without a client-file grant (direct or work-group) and no `*`:
```json
{ "error": "FORBIDDEN", "message": "No client-file grant for <clientFileId>" }
```
(deactivated accounts: `"Account is deactivated"`).

### 2) Get a client file by id (with folders)

```
GET {{base}}/api/v1/client-files/dddddddd-dddd-dddd-dddd-dddddddddddd
Authorization: Bearer {{firm_admin_jwt}}
```

200: same shape as above (`matterRef` may be `null` for legacy rows).
404 for a foreign-tenant / deleted / unknown file id.

### 3) Preventing a duplicate dedicated file

```
POST {{base}}/api/v1/client-files
Authorization: Bearer {{firm_admin_jwt}}
Content-Type: application/json
```
```json
{
  "clientId": "550e8400-e29b-41d4-a716-446655440000",
  "matterRef": "DEFAULT",
  "name": "Second default file"
}
```

409 — the client already has its dedicated file:
```json
{ "error": "CONFLICT", "message": "Client '<clientId>' already has a dedicated (DEFAULT) client file" }
```

Non-default matter files remain legal:
```json
{ "clientId": "550e8400-e29b-41d4-a716-446655440000", "matterRef": "MATTER-9", "name": "Matter 9" }
```
→ 201.

---

## SQL verification

Run as `haawks_app` (RLS-filtered) or `haawks_migrator`/`postgres` (unfiltered):

```sql
-- Set the tenant context (mirror of TenantAwareDataSource)
SELECT set_config('app.current_tenant', '<tenant-id>', false);

-- A. Every live client has exactly one live dedicated file
SELECT c.id, c.name,
       count(DISTINCT cf.id) FILTER (WHERE cf.matter_ref = 'DEFAULT') AS dedicated_files
FROM tenant_common.clients c
LEFT JOIN tenant_common.client_files cf
       ON cf.client_id = c.id AND cf.tenant_id = c.tenant_id
      AND cf.deleted_at IS NULL
WHERE c.deleted_at IS NULL
GROUP BY c.id, c.name
HAVING count(DISTINCT cf.id) FILTER (WHERE cf.matter_ref = 'DEFAULT') = 0;
-- Expect 0 rows (V22 backfill + app-layer self-heal guarantee this).

-- B. The unique-index guard (second DEFAULT must fail)
BEGIN;
INSERT INTO tenant_common.client_files
  (id, tenant_id, firm_id, client_id, matter_ref, name, status)
VALUES
  (gen_random_uuid(), '<tenant-id>', '<firm-id>', '<client-id>',
   'DEFAULT', 'dup default', 'ACTIVE');
ROLLBACK;
-- Expect: 23503 duplicate key value violates unique constraint
-- "idx_client_files_dedicated"

-- C. Multiple NON-default matter files are legal
SELECT matter_ref, name FROM tenant_common.client_files
WHERE client_id = '<client-id>' AND tenant_id::text = current_setting('app.current_tenant')
ORDER BY matter_ref;

-- D. Folders under the dedicated file (what GET .../file returns)
SELECT f.id, f.name, f.parent_id, f.path, f.sort_order
FROM tenant_common.folders f
JOIN tenant_common.client_files cf ON cf.id = f.client_file_id
WHERE cf.client_id = '<client-id>'
  AND cf.matter_ref = 'DEFAULT'
  AND cf.deleted_at IS NULL AND f.deleted_at IS NULL
ORDER BY f.sort_order, f.name;

-- E. Cross-tenant isolation: flip the GUC, nothing from the other tenant is visible
SELECT set_config('app.current_tenant', '<other-tenant-id>', false);
SELECT count(*) FROM tenant_common.client_files
WHERE client_id = '<client-id>';          -- 0

-- F. Backfill idempotency: re-running the V22 INSERT adds nothing
SELECT c.name FROM tenant_common.clients c
WHERE c.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM tenant_common.client_files cf
                  WHERE cf.client_id = c.id AND cf.tenant_id = c.tenant_id
                    AND cf.matter_ref = 'DEFAULT' AND cf.deleted_at IS NULL);
-- Expect 0 rows after the first V22 run.
```

---

## Notes

- **Client creation** (Phase 3, `ClientService.create`) already auto-creates
  the dedicated file with `matter_ref = 'DEFAULT'`; Phase 5 reuses the same
  naming convention and adds the self-healing path for legacy clients.
- `GET /client-files` (list) intentionally does **not** embed folders —
  only the two detail endpoints populate `folders`, keeping list cheap.
- Invalid UUIDs on `{clientFileId}`/`{clientId}` fail Spring's path-variable
  binding to `java.util.UUID` with 400 before any service logic runs.
