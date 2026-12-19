# Phase 6 — Client Staff & Partner Assignment: Postman Examples & SQL Verification

Base URL: `http://localhost:8080` · Auth: `Authorization: Bearer <jwt>`

**Design note:** an "assignment" is **not a new table**. It is a `write` grant
on the client's dedicated client file in the existing `client_file_grants`
model (§405/§406). Assigning a user = granting; un-assigning = revoking
(`revoked_at` soft delete). Work-group memberships keep working in parallel
(`hasAccess` already combines both); no WorkGroup functionality was
duplicated and no new roles were created.

| # | Method | Path | Permission | Notes |
|---|--------|------|-----------|-------|
| 1 | `POST` | `/api/v1/clients/{clientId}/assignments` | `user:manage` (Firm Admin) | 201 · 409 duplicate · 400 ineligible role |
| 2 | `GET` | `/api/v1/clients/{clientId}/assignments` | `user:manage` | All active assignments |
| 3 | `DELETE` | `/api/v1/clients/{clientId}/assignments/{userId}` | `user:manage` | 404 when user not assigned |
| 4 | `GET` | `/api/v1/clients/my-clients` | firm auth only | Caller's OWN assignments (direct + work-group) |

Eligible roles: `STAFF`, `PARTNER`, `ACCOUNTANT` (or any role carrying a
`client_file:*` permission). `READ_ONLY` / `CLIENT` / `FIRM_ADMIN` are
ineligible — admins never *need* an assignment (`*` bypasses grants),
portal/read-only roles must not gain client-file write access.

---

## Postman

### 1) Assign staff to a client

```
POST {{base}}/api/v1/clients/550e8400-e29b-41d4-a716-446655440000/assignments
Authorization: Bearer {{firm_admin_jwt}}
Content-Type: application/json
```
```json
{ "userId": "11111111-0000-0000-0000-000000000001" }
```

201:
```json
{
  "id": "aaaa…-grant-id",
  "clientId": "550e8400-e29b-41d4-a716-446655440000",
  "userId": "11111111-0000-0000-0000-000000000001",
  "userName": "J. Doe",
  "role": "STAFF",
  "clientFileId": "22222222-2222-2222-2222-222222222222",
  "permission": "write",
  "assignedAt": "2026-11-30T06:00:00Z"
}
```

Errors:
```json
{ "error": "CONFLICT",    "message": "User is already assigned to this client" }        // 409 duplicate
{ "error": "BAD_REQUEST", "message": "Role 'READ_ONLY' is not eligible for client assignment …" } // 400
{ "error": "NOT_FOUND",  "message": "User not found in this firm: <userId>" }            // 404 unknown/cross-firm user
{ "error": "NOT_FOUND",  "message": "Client not found: <clientId>" }                     // 404 unknown/cross-tenant client
```

### 2) List assignments

```
GET {{base}}/api/v1/clients/550e8400-e29b-41d4-a716-446655440000/assignments
Authorization: Bearer {{firm_admin_jwt}}
```
200:
```json
[
  { "id": "…", "clientId": "550e8400-…", "userId": "1111…01", "userName": "J. Doe",
    "role": "STAFF", "clientFileId": "2222…", "permission": "write", "assignedAt": "…" },
  { "id": "…", "clientId": "550e8400-…", "userId": "1111…02", "userName": "P. Partner",
    "role": "PARTNER", "clientFileId": "2222…", "permission": "write", "assignedAt": "…" }
]
```

### 3) Revoke an assignment

```
DELETE {{base}}/api/v1/clients/550e8400-e29b-41d4-a716-446655440000/assignments/11111111-0000-0000-0000-000000000001
Authorization: Bearer {{firm_admin_jwt}}
```
204 No Content · 404 when the user is not assigned (or is from another firm).

After this, the staff user's `GET /clients/my-clients` no longer lists the
client, and `GET /grants/check?userId=…&clientFileId=…` returns `false`.

### 4) My clients (the assigned staff logs in)

```
GET {{base}}/api/v1/clients/my-clients
Authorization: Bearer {{staff_jwt}}
```
200 — only clients the caller is personally assigned to:
```json
[
  { "clientId": "550e8400-…", "name": "Acme Ltd", "status": "ACTIVE", "permission": "direct" },
  { "clientId": "7777…",     "name": "Beta Co",  "status": "ACTIVE", "permission": "work_group" }
]
```
`permission`: `"direct"` = Phase 6 assignment grant; `"work_group"` = existing
§406 work-group membership. Archived clients never appear.

---

## SQL verification

Run as `nexora_app` (RLS-filtered) or `nexora_migrator` (unfiltered):

```sql
SELECT set_config('app.current_tenant', '<tenant-id>', false);

-- A. Active assignments on a client's dedicated file
SELECT g.user_id, u.first_name, u.last_name, r.name AS role,
       g.permission, g.granted_at
FROM tenant_common.client_file_grants g
JOIN tenant_common.client_files cf ON cf.id = g.client_file_id
JOIN tenant_common.users u         ON u.id = g.user_id
LEFT JOIN tenant_common.roles r    ON r.id = u.role_id
WHERE cf.client_id = '<client-id>' AND cf.matter_ref = 'DEFAULT'
  AND g.tenant_id::text = current_setting('app.current_tenant', true)
  AND g.revoked_at IS NULL
  AND (g.expires_at IS NULL OR g.expires_at > NOW());
-- Expect one row per assigned user.

-- B. A revoked assignment is a soft delete (grant row kept, access cut)
SELECT id, revoked_at IS NOT NULL AS revoked
FROM tenant_common.client_file_grants
WHERE user_id = '<userId>' AND client_file_id = '<dedicated-file-id>';
-- After DELETE …/assignments/<userId> → revoked = true.

-- C. Effective access check (direct grant OR work-group membership)
SELECT (
  EXISTS (
    SELECT 1 FROM tenant_common.client_file_grants g
    WHERE g.user_id = '<staff-user-id>'
      AND g.client_file_id = '<dedicated-file-id>'
      AND g.tenant_id::text = current_setting('app.current_tenant', true)
      AND g.revoked_at IS NULL
      AND (g.expires_at IS NULL OR g.expires_at > NOW())
  ) OR EXISTS (
    SELECT 1 FROM tenant_common.work_group_members m
    WHERE m.user_id = '<staff-user-id>'
      AND m.client_file_id = '<dedicated-file-id>'
      AND m.tenant_id::text = current_setting('app.current_tenant', true)
      AND m.permission IN ('read', 'write')
  )
) AS has_access;
-- true while assigned; false after revocation.

-- D. Cross-tenant isolation: grants are tenant-scoped; flip the GUC and the
--    other tenant's assignments are invisible
SELECT set_config('app.current_tenant', '<other-tenant-id>', false);
SELECT count(*) FROM tenant_common.client_file_grants
WHERE client_file_id = '<dedicated-file-id>';   -- 0

-- E. Audit trail entries for assign / unassign
SELECT action, details->>'user_id' AS user_id, occurred_at
FROM tenant_common.audit_events
WHERE action IN ('client.assigned', 'client.unassigned')
ORDER BY occurred_at DESC LIMIT 10;
```
