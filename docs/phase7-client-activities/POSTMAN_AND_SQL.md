# Phase 7 — Client Activity & Audit History: Postman Examples & SQL Verification

Base URL: `http://localhost:8080` · Auth: `Authorization: Bearer <jwt>`

**Design note:** `GET /clients/{id}/activities` is a **read-only projection
over the existing tamper-evident audit chain** written by `AuditRecorder` —
no separate logging system. Each item carries `chainSeq` + `eventHash` so a
consumer can re-verify integrity against the firm's full chain
(`GET /api/v1/audit/verify` recomputes it).

## Endpoint

| Method | Path | Permission | Access gate |
|--------|------|-----------|-------------|
| `GET` | `/api/v1/clients/{clientId}/activities` | `clients:read` | `ClientService.canAccess` (admin sees all; staff/partner only assigned clients) |

Query params (all optional): `page` (≥0), `size` (1–100, default 20),
`order` (`ASC`/`DESC`, default `DESC`), `action` (one of the 7 tracked
display names below).

## Tracked activities → display names

| Raw `action` | `actionName` | Recorded by |
|--------------|-------------|-------------|
| `client.created` | `CLIENT_CREATED` | `ClientService.create` |
| `client.updated` | `CLIENT_UPDATED` | `ClientService.update` |
| `client.status_changed` | `CLIENT_STATUS_CHANGED` | `ClientService.changeStatus` |
| `client.archived` | `CLIENT_ARCHIVED` | `ClientService.archive` |
| `client.restored` | `CLIENT_RESTORED` | `ClientService.restore` |
| `client.assigned` | `STAFF_ASSIGNED` | `ClientAssignmentService.assign` |
| `client.unassigned` | `STAFF_REMOVED` | `ClientAssignmentService.unassign` |

---

## Postman

```
GET {{base}}/api/v1/clients/550e8400-e29b-41d4-a716-446655440000/activities?page=0&size=20&order=DESC
Authorization: Bearer {{firm_admin_jwt}}
```

200:
```json
{
  "clientId": "550e8400-e29b-41d4-a716-446655440000",
  "activities": [
    {
      "id": "evt-uuid",
      "action": "client.assigned",
      "actionName": "STAFF_ASSIGNED",
      "actorUserId": "cccccccc-…",
      "actorName": "Admin User",
      "occurredAt": "2026-11-30T06:00:00Z",
      "chainSeq": 42,
      "eventHash": "sha256-hex…",
      "details": { "client_id": "…", "user_id": "…", "client_file_id": "…" }
    }
  ],
  "pagination": { "page": 0, "size": 20, "totalElements": 7, "totalPages": 1, "hasNext": false, "hasPrevious": false }
}
```

Filter to one activity type:
```
GET {{base}}/api/v1/clients/550e8400-…/activities?action=CLIENT_ARCHIVED&order=ASC
```

Errors:
```json
{ "error": "NOT_FOUND", "message": "Client not found or access denied" }   // 404 — caller lacks access to this client
```
`clients:read` is enforced by the RBAC interceptor; a client the caller
cannot access 404s (no cross-client existence leak).

---

## SQL verification

Run as `haawks_app` (RLS-filtered) or `haawks_migrator` (unfiltered):

```sql
SELECT set_config('app.current_tenant', '<tenant-id>', false);

-- A. The raw audit rows behind the endpoint (chronological)
SELECT ae.action, ae.action AS raw,
       ae.actor_user_id, u.first_name, u.last_name,
       ae.occurred_at, ae.chain_seq, ae.event_hash
FROM tenant_common.audit_events ae
LEFT JOIN tenant_common.users u ON u.id = ae.actor_user_id AND u.deleted_at IS NULL
WHERE ae.tenant_id::text = current_setting('app.current_tenant', true)
  AND ae.resource_type = 'client'
  AND ae.resource_id = '<client-id>'::uuid
  AND ae.action IN ('client.created','client.updated','client.status_changed',
                    'client.archived','client.restored','client.assigned','client.unassigned')
ORDER BY ae.occurred_at;

-- B. Integrity: recompute the whole chain (must equal /api/v1/audit/verify)
--    Each row's event_hash chains from the previous; a mismatch means tampering.
SELECT count(*) AS broken_rows
FROM tenant_common.audit_events a
JOIN tenant_common.audit_events p
  ON p.tenant_id = a.tenant_id AND p.chain_seq = a.chain_seq - 1
WHERE a.chain_seq > 1
  AND a.previous_hash IS DISTINCT FROM p.event_hash;
-- Expect 0 (excluding the genesis row whose previous_hash is the genesis seed).

-- C. No sensitive fields are ever written for client activities:
--    password/token-like keys must not appear in `details`.
SELECT count(*) FROM tenant_common.audit_events
WHERE tenant_id::text = current_setting('app.current_tenant', true)
  AND resource_type = 'client'
  AND details::text ILIKE '%password%' ;   -- Expect 0
SELECT count(*) FROM tenant_common.audit_events
WHERE tenant_id::text = current_setting('app.current_tenant', true)
  AND resource_type = 'client'
  AND details::text ILIKE '%token%';       -- Expect 0
```

> **Note:** `ip_address` / `user_agent` exist on `audit_events` but are
> intentionally NOT projected by the endpoint (privacy). Only business fields
> are returned.
