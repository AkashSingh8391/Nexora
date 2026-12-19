# Local Manual Testing — Sprint 2 (auth + RBAC) & Week 3 (roles, MFA, grants, work groups, tasks, evidence)

Canonical runbook for testing **by hand**: Docker infra, backend services,
the web frontend, and the exact click-throughs / curls you need to prove the sprint.
Includes the automated E2E command suites (Week 2 + Week 3) in section 7.
Last updated after the "password authentication failed for user postgres" incident —
**read the Traps section first**, it explains the two most likely failures.

---

## ⚠️ Traps you've already hit (read this before anything else)

### Trap 1 — a local Postgres on 5432 shadows the Docker container

The service code *used* to default to `localhost:5432` (user `nexora`). If a local
Postgres install runs on 5432 on your machine, the service connects to **that**
instance and fails with `password authentication failed for user "postgres"` —
even though your Docker container on 5433 is perfectly healthy.

**Fixed in code** (both `core-app` and `identity-service` now default to
`5433 / nexora_app / nexora_app` — the V9 RLS runtime role; Flyway uses
`nexora_migrator`), but:

- If you ever see that exact error, first run:
  ```powershell
  netstat -ano | findstr :5432 | findstr LISTENING   # who owns 5432?
  ```
  A Docker `sachiva-postgres`-style container or a Windows Postgres service is the usual culprit.
- Check `docker ps` for port conflicts: `5433` must map to your `nexora-postgres`,
  `6379`/`6380` to your `nexora-redis`.

### Trap 2 — Redis host port ≠ 6379

The services default to `REDIS_PORT=6379`. If 6379 is taken by another stack
(e.g. `sachiva-redis`), you had no choice but to map Redis to a different host
port (say 6380) — then you **must** tell the services: `REDIS_PORT=6380`.
Login itself works without Redis, but **OTP send/verify and refresh-token
revocation will fail** if Redis isn't reachable.

### Trap 3 — env vars only, not yml

The services read `DB_URL / DB_USER / DB_PASS / REDIS_HOST / REDIS_PORT` from
**environment variables** (see `DataSourcesConfig.kt`). Setting them in
`application.yml` does nothing. In PowerShell: `$env:DB_URL="..."; .\gradlew.bat ...`
on the *same command line*, or one line per var before the gradle call.

---

## 1 · Infrastructure

```powershell
# Postgres — host port 5433, user/postgres, db "nexora"   (matches code defaults)
docker run -d --name nexora-postgres `
  -e POSTGRES_DB=nexora -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=postgres `
  -p 5433:5432 postgres:15-alpine

# The runtime role connects as nexora_app/nexora_app and Flyway as
# nexora_migrator/nexora_migrator — V9__complete_tenant_rls.sql creates both
# roles and the RLS policies automatically on the first migration run
# (a dev DB owned by `postgres` is fine; it acts as the DBA role).

# Redis — keep host port 6379 if free; otherwise pick 6380 and set REDIS_PORT below
docker run -d --name nexora-redis -p 6379:6379 redis:7-alpine

# health checks
docker exec nexora-postgres psql -U postgres -d nexora -c "select 1"
docker exec nexora-redis redis-cli ping            # → PONG
```

> **First boot on a fresh container — bootstrap the RLS roles as `postgres`.**
> V9 (`V9__complete_tenant_rls.sql`) creates the `nexora_app` (runtime, NOBYPASSRLS)
> and `nexora_migrator` (Flyway, BYPASSRLS) roles itself, but the migration
> run that creates them must connect as a role that can manage roles. So the
> **first** core-app run on a fresh DB overrides the migrator creds:
>
> ```powershell
> $env:FLYWAY_USER="postgres"; $env:FLYWAY_PASS="postgres"
> .\gradlew.bat :services:core-app:bootRun
> ```
>
> V9 creates both roles. The first core-app boot applies the shared schema and
> RLS policies before identity/capture services connect with `nexora_app`.
> **Subsequent boots use the app role for runtime and the separate Flyway
> credential** from `.env`; never set runtime `DB_USER=postgres`.

> Alternative: `docker compose -f docker/docker-compose.yml up` — but that compose
> file uses `nexora/nexora` on 5432; the manual commands above match the current
> code defaults. Update the compose file to match if you prefer it.

> **RLS verification:** with Postgres up (roles + migrations applied by core-app,
> or the `V1→V9` chain as a DBA role), run
> `bash scripts/rls-integration-verification.sh` (set `RLS_PG_CONTAINER` /
> `RLS_DATABASE` if your container differs). It proves, as the `nexora_app`
> runtime role: missing-context fail-closed, tenant + firm scoped reads, and
> cross-tenant SELECT/INSERT/UPDATE/DELETE/FK rejection.

## 2 · Run the services

```powershell
# One-shot (recommended): ./start-backend.sh
#   core-app :8080 + identity :8082 in two terminals, waits for the port,
#   reads .env + services/<svc>/.env. Stop: kill the tmux session / Ctrl+C.

# Or manually — identity-service → :8082 (SERVER_PORT override; yml default is 8081)
$env:SERVER_PORT="8082"; $env:DB_URL="jdbc:postgresql://localhost:5433/nexora"
# runtime + migrator roles default to nexora_app/nexora_app and
# nexora_migrator/nexora_migrator (V9). On a FRESH database, override
# FLYWAY_USER/FLYWAY_PASS to the DBA role for the first run (bootstrap step above).
# only if your Redis host port differs from 6379:
$env:REDIS_PORT="6380"
.\gradlew.bat :services:identity-service:bootRun

# core-app → :8080  (same env vars, different terminal)
$env:SERVER_PORT="8080"
.\gradlew.bat :services:core-app:bootRun
```

Healthy startup = `Tomcat started on port 8082` + Flyway "Successfully applied ... migration(s)".
Flyway auto-creates the `tenant_common` schema and applies V8 (roles/MFA/grants/work
groups/tasks) + identity's V9 (user_devices) on first boot. The `dev` profile
(`--spring.profiles.active=dev`) logs SQL and surfaces OTP/activation codes as `debugCode`
(`identity.debug=true` — required by the E2E suites).

**After any backend commit, restart both services** — the E2E suites test the running
code, not the repo.

## 3 · Register + activate + login (backend)

The onboarding wizard at `:5173/register` is the UI path for new firms. For CLI /
API testing, use the backend endpoints:

```bash
# register a firm (auto-provisions tenant + FIRM_ADMIN role with ["*"] + PENDING user)
curl -s -X POST http://localhost:8082/api/v1/auth/register \
  -H 'Content-Type: application/json' -d '{
    "tenantId":"3f0c9f2e-0000-4000-8000-000000000001",
    "firmName":"Acme & Whitmore LLP",
    "adminEmail":"admin@acme.co.uk",
    "adminPassword":"S3cure!2026"
  }'
# → 201 {firmId, userId, roleId, message}
# repeat → 400 "Firm already exists for this tenant"

# Activate: PENDING → ACTIVE (two-step email-code; login already works while PENDING)
TOK=$(curl -s -X POST http://localhost:8082/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"admin@acme.co.uk","password":"S3cure!2026"}' | jq -r .accessToken)
curl -s -X POST http://localhost:8082/api/v1/auth/email-code -H "Authorization: Bearer $TOK"
# → {masked, debugCode:"123456"}   (needs IDENTITY_DEBUG=true)
curl -s -X POST http://localhost:8082/api/v1/auth/verify-email \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' \
  -d '{"code":"123456"}'
# → 200; DB status now ACTIVE

# Two-step email-code login (no password; wrong code / unknown email → 400)
curl -s -X POST http://localhost:8082/api/v1/auth/login-code \
  -H 'Content-Type: application/json' -d '{"email":"admin@acme.co.uk"}'
# → {expiresIn:300, masked:"a***@acme.co.uk", debugCode:"123456"}   (rate-limited → 429)
curl -s -X POST http://localhost:8082/api/v1/auth/verify-code \
  -H 'Content-Type: application/json' \
  -d '{"email":"admin@acme.co.uk","code":"123456"}'
# → 200 with full token pair (same shape as /login)

# MFA (Week 3; §120 "Require MFA for Firm Admins")
curl -s -X POST http://localhost:8082/api/v1/auth/mfa/enable -H "Authorization: Bearer $TOK"
# → 200 {status:"enabled"}
curl -s -X POST http://localhost:8082/api/v1/auth/login \
  -H 'Content-Type: application/json' -d '{"email":"admin@acme.co.uk","password":"S3cure!2026"}'
# → MFA gate: refreshToken=null + 300s challenge token (save it as $CHALLENGE_TOKEN)
CODE=$(curl -s -X POST http://localhost:8082/api/v1/auth/login-code \
  -H 'Content-Type: application/json' -d '{"email":"admin@acme.co.uk"}' | jq -r .debugCode)
curl -s -X POST http://localhost:8082/api/v1/auth/mfa/verify \
  -H 'Content-Type: application/json' \
  -d "{\"email\":\"admin@acme.co.uk\",\"code\":\"$CODE\",\"mfaToken\":\"$CHALLENGE_TOKEN\"}"
# → full token pair   · wrong code → 400
curl -s -o /dev/null -X POST http://localhost:8082/api/v1/auth/mfa/disable -H "Authorization: Bearer $TOK"
# → 204

# Device review (Week 3; §120 "review active devices, end sessions")
curl -s -X POST http://localhost:8082/api/v1/devices -H "Authorization: Bearer $TOK" \
  -H 'Content-Type: application/json' -d '{"deviceName":"Office laptop","deviceType":"browser"}'
# → 200 {id, deviceName, ...}
curl -s http://localhost:8082/api/v1/devices -H "Authorization: Bearer $TOK"
# → active (non-revoked) devices
curl -s -o /dev/null -X DELETE http://localhost:8082/api/v1/devices/<deviceId> -H "Authorization: Bearer $TOK"
# → 204

# Phone OTP (separate path; Swagger at :8082/swagger-ui.html)
curl -s -X POST http://localhost:8082/api/v1/auth/send-otp \
  -H 'Content-Type: application/json' -d '{"phone":"+447700900000"}'
# → {expiresIn:300, masked:"****9000", debugCode:"123456"}   (rate-limited after a few → 429 body)
curl -s -X POST http://localhost:8082/api/v1/auth/verify \
  -H 'Content-Type: application/json' \
  -d '{"phone":"+447700900000","code":"123456"}'
# → 200 on correct · 401 on wrong/expired

# Refresh rotation (one-time use; replaying the old token → 400) + logout / revoke-all
curl -s -X POST http://localhost:8082/api/v1/auth/refresh \
  -H 'Content-Type: application/json' -d '{"refreshToken":"<current>"}'
# → new pair
curl -s -o /dev/null -X POST "http://localhost:8082/api/v1/auth/logout?refreshToken=<tok>" \
  -H "Authorization: Bearer $TOK"                                    # → 204
curl -s -X POST http://localhost:8082/api/v1/auth/revoke-sessions \
  -H "Authorization: Bearer $TOK"                                    # → {"revoked_sessions":N}
```

## 4 · RBAC on core-app (role-level + object-level, Weeks 2+3)

Two layers:
1. **Role-level** — `@RequirePermission` on every controller endpoint, enforced by
   `RBACInterceptor` (fail-closed; every denial is sealed into the audit chain as
   `security.rbac_denied`).
2. **Object-level** — client-file operations also check *grants* (direct grant OR
   work-group membership grant; §405 "Staff start with no client-file grant").
   `FIRM_ADMIN` (`["*"]`) bypasses the grant layer by construction.

Identity: **only** a verified Bearer JWT (claims published by `JwtContextFilter`)
establishes the tenant context. The `X-Tenant-ID` / `X-Firm-ID` / `X-User-ID` /
`X-Role-Permissions` request headers are no longer read as security inputs —
the tenant claim keys the RLS session GUC, so a spoofable header would let a
client pick which tenant's rows it can touch. Every `/api/v1/...` endpoint
requires a Bearer token from identity-service.

| Request | Expected |
|---|---|
| `POST /api/v1/firms` without a Bearer token | **401** `{"error":"MISSING_AUTHENTICATED_TENANT"}` |
| `POST /api/v1/firms` as a STAFF JWT (role claims lack `firm:write`) | **403** |
| `POST /api/v1/firms` as a FIRM_ADMIN JWT (`["*"]`) | **201** (wildcard) |
| `GET /api/v1/client-files` as STAFF, no grants | **200, empty list** (grant-gated) |
| `GET /api/v1/client-files` as FIRM_ADMIN | **200, full firm catalog** (admin bypass) |
| `POST /api/v1/client-files` as STAFF | **403** (needs `client_file:write`) |
| `GET /api/v1/client-files/{id}/preview` as STAFF with read grant | **200** (role `client_file:preview` + object grant) |
| `POST /api/v1/grants` as STAFF | **403** (needs `user:manage`) |
| `POST /api/v1/work-groups` as STAFF | **403** (needs `work_group:write`) |
| `GET /api/v1/tasks/my` as STAFF | **200, only tasks assigned to them** |
| `POST /api/v1/evidence/export` as STAFF | **403** (needs `evidence:export`) |
| unauthenticated on any `/api/v1/...` protected route | **400/401/403** — never a data leak |

```bash
# role-level check — get the token via identity-service (section 3), then:
curl -s -i -X POST http://localhost:8080/api/v1/firms \
  -H "Authorization: Bearer $STAFF_TOK" \
  -H 'Content-Type: application/json' -d '{"name":"X"}' | head -1   # 403 (no firm:write)

# grant-gated object level (JWT from identity)
curl -s http://localhost:8080/api/v1/client-files -H "Authorization: Bearer $STAFF_TOK"
# → [] for an ungranted staff member; add a grant via /grants (as FIRM_ADMIN) and re-run

# evidence pack + live chain verification (admin)
curl -s -X POST http://localhost:8080/api/v1/evidence/export -H "Authorization: Bearer $ADMIN_TOK" \
  -H 'Content-Type: application/json' -d '{}'
curl -s http://localhost:8080/api/v1/evidence/integrity -H "Authorization: Bearer $ADMIN_TOK"
# → {"chainOk":true,...}
```

### Week 3 endpoint cheat-sheet (all on `:8080/api/v1`)

```bash
CORE=http://localhost:8080/api/v1        # + get $TOKA (FIRM_ADMIN) and $STAFF_TOK
                                         #   (STAFF) access tokens via section 3
# Roles: FIRM_ADMIN + STAFF auto-seeded on first /team access
curl -s $CORE/team/roles -H "Authorization: Bearer $TOKA"

# Client-file grants (§405/§406)
curl -s -X POST $CORE/grants -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' \
  -d '{"userId":"<staff-uuid>","clientFileId":"<client-file-uuid>","permission":"read"}'
curl -s "$CORE/grants/check?userId=<staff>&clientFileId=<file>" -H "Authorization: Bearer $TOKA"
curl -s "$CORE/grants/effective?userId=<staff>" -H "Authorization: Bearer $TOKA"   # direct + group grants merged
curl -s -o /dev/null -X DELETE $CORE/grants/<grantId> -H "Authorization: Bearer $TOKA"   # → 204

# Work Groups + members with scoped grant (§407, §406 acceptance case)
WG=$(curl -s -X POST $CORE/work-groups -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' -d '{"name":"Engagement 1","clientId":"<client-uuid>"}' | jq -r .id)
curl -s -X POST $CORE/work-groups/$WG/members -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' \
  -d '{"userId":"<staff-uuid>","clientFileId":"<file-uuid>","permission":"read"}'
curl -s $CORE/work-groups/$WG/members -H "Authorization: Bearer $TOKA"
curl -s -o /dev/null -X POST $CORE/work-groups/$WG/archive -H "Authorization: Bearer $TOKA"   # 204, history read-only
curl -s -o /dev/null -X POST $CORE/work-groups/$WG/reopen   -H "Authorization: Bearer $TOKA"   # 204

# Tasks + My Tasks (§407)
curl -s -X POST $CORE/tasks -H "Authorization: Bearer $STAFF_TOK" \
  -H 'Content-Type: application/json' \
  -d '{"title":"Check VAT ledger","assigneeId":"<staff-uuid>","priority":"HIGH","dueDate":"2026-12-01T09:00:00Z"}'
curl -s $CORE/tasks/my -H "Authorization: Bearer $STAFF_TOK"
curl -s -X PATCH "$CORE/tasks/<id>/status?status=COMPLETED" -H "Authorization: Bearer $TOKA"
curl -s -X PATCH "$CORE/tasks/<id>/assignee?assigneeId=<other-staff>" -H "Authorization: Bearer $TOKA"

# MFA + devices live on :8082 — see section 3 (mfa/enable → login challenge → mfa/verify)
```

## 5 · The frontend (the actual Sprint 2 click-through)

```powershell
cd clients\web
npm install
npm run dev            # → http://localhost:5173
```

The Vite dev proxy routes `/api/v1/auth` → identity (port from
`HAAKWS_IDENTITY_PORT` in `clients/web/.env`, currently **8082**) and the rest of
`/api` → core (`HAAKWS_CORE_PORT`, 8080) — see `vite.config.ts`, so the UI reaches
both services with no CORS fuss.

| # | Where | Action | Expected |
|---|---|---|---|
| 1 | `:5173` | open | lands on **Sign in** card (unauthenticated) |
| 2 | Sign in | `admin@acme.co.uk` / `S3cure!2026` | "Signing in…" → **redirects to /files**; sidebar + **Settings** visible (ADMIN has `*`); role badge in sidebar footer |
| 3 | Sign in | any email / `wrongpass` | red **Alert** under the form, stays on /login |
| 4 | DevTools → Application → Local Storage | after success | `nexora-auth` key holds `{user, accessToken, refreshToken, permissions}` |
| 5 | hard-refresh (F5) on /files | still logged in (persisted session) | no re-login prompt |
| 6 | sidebar → **Sign out** | back to /login; `nexora-auth` cleared from localStorage | |
| 7 | DevTools → Network on login | `POST /api/v1/auth/login` = 200 with the token pair | proves proxy chain UI→Vite→identity-service |

**RBAC visible in the UI:** the Settings menu item is gated by
`hasPermission("firm:write")` in `Shell.tsx`. A logged-in user whose role lacks it
sees the menu without Settings.

## 6 · Failure cheat-sheet

| Symptom | Cause / fix |
|---|---|
| `password authentication failed for user "postgres"` at boot | connecting to a **5432** instance, not your 5433 container (Trap 1). Confirm `DB_URL` is set or defaults are the new 5433 ones |
| Boot OK, but `send-otp` / `verify` 500s | Redis unreachable — `REDIS_PORT` mismatch (Trap 2) |
| `401 MISSING_AUTHENTICATED_TENANT` on core-app | no Bearer token (or unverified/foreign token) — headers alone no longer open an endpoint |
| `403 FORBIDDEN` on a core-app write | the JWT's role claims lack the permission or `*` — **correct behaviour** |
| UI Sign-in spins forever | check DevTools Network: request must show `:5173/api/v1/auth/login` 200; a 404 means the Vite proxy wasn't reloaded after `vite.config.ts` changed (restart `npm run dev`) |
| `500` + SQL error at first boot | Postgres not running, or wrong `DB_URL` host/port |
| `Firm already exists for this tenant` | register is idempotent per tenant+firm — use a different `tenantId` UUID |
| E2E suites see old behaviour (e.g. `ADMIN` role, no `/grants`) | services still running pre-Week-3 code — restart both (`./start-backend.sh` kills the ports; re-run), migrations V8/V9 apply on boot |
| `/devices` 500s but auth works | `user_devices` table missing — core's V8 or identity's V9 hasn't run; check Flyway logs on both services |
| E2E `email-code` returns no `debugCode` | identity-service missing `IDENTITY_DEBUG=true` — codes are withheld in non-debug mode |
| staff sees every client file on `GET /client-files` | STAFF role row predates Week 3, or the request's role claims carry `*`; re-login (JWT claims are minted at login) and check `X-Role-Permissions` in the token payload |
| `/grants/check` says `hasAccess:true` after revoke | checking the wrong user/file, or the grant's `revoked_at` was set but you're re-checking the *work-group* grant — both layers are honoured; clear the group membership too |

## 7 · Automated E2E suites (the "prove it" commands)

Three suites, all live against the running stack. Each exits 0 only on a full pass
and prints a `✅ n passed · ❌ m failed · ⚠️ k doc-gaps` summary.

**Prerequisites for all three:**

- P1 docker infra up: `nexora-p1-postgres` (healthy), `nexora-p1-redis`, kafka, localstack — `docker ps`
- Both services running the **current code** (restart after any backend commit!):
  `core-app :8080` + `identity :8082` — verify with `curl -s -o /dev/null -w "%{http_code}" http://localhost:8080/actuator/health` (want 200, same on :8082)
- `IDENTITY_DEBUG=true` on identity-service → OTP/activation codes surface as `debugCode` in responses (required by weeks 2+3)
- `.env.remote` at the repo root for shared-DB psql checks (the suites talk to `nexora-p1-postgres` as their psql client)
- `node` on PATH (the suites use it for JSON extraction)

```bash
# Week 2 — sign-in & authentication (31 checks: register → activation →
# JWT principal → 2-step code login → refresh rotation → RBAC matrix →
# cross-tenant negatives → suspended 409 → 429 rate limiting)
bash scripts/week2-auth-e2e.sh

# Week 2 — firm verification & onboarding (Q16-Q21 profile whitelist,
# PENDING-life, activation, firm isolation, wizard)
bash scripts/week2-firm-onboarding-e2e.sh

# Week 3 — Firm Admin/Staff roles, MFA + device review, client-file grants
# (incl. the §406 direct-vs-group access acceptance case), work groups +
# tasks + My Tasks, evidence export, staff RBAC negatives
bash scripts/week3-roles-workgroups-e2e.sh
```

Each suite is **idempotent** (fresh random tenant/firm names per run, DB rows
scoped to that tenant) — safe to re-run; the audit chain just grows.

### Quick smoke test (30-second version of Week 3)

```bash
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
# 1. register + activate + login
REG=$(curl -s -X POST http://localhost:8082/api/v1/auth/register -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"Smoke\",\"adminEmail\":\"smoke-$TENANT@test\",\"adminPassword\":\"Sm0ke!2026\"}")
FIRMID=$(echo "$REG" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>process.stdout.write(JSON.parse(s).firmId))")
TOK=$(curl -s -X POST http://localhost:8082/api/v1/auth/login -H 'Content-Type: application/json' \
  -d "{\"email\":\"smoke-$TENANT@test\",\"password\":\"Sm0ke!2026\"}" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>process.stdout.write(JSON.parse(s).accessToken))")
# 2. role catalog has FIRM_ADMIN + STAFF
curl -s http://localhost:8080/api/v1/team/roles -H "Authorization: Bearer $TOK" | grep -c FIRM_ADMIN   # want ≥ 1
# 3. evidence integrity — chain must verify ok
curl -s http://localhost:8080/api/v1/evidence/integrity -H "Authorization: Bearer $TOK"                # want "chainOk":true
```

## 8 · Tear down

```powershell
docker stop nexora-postgres nexora-redis
docker rm   nexora-postgres nexora-redis
# (optional) docker volume rm ... if you started via compose
```

---

*Keep this file current whenever `DataSourcesConfig.kt` defaults or the proxy map
change — that drift is exactly what caused the last two "by hand" failures.*
