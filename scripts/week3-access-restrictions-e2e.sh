#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — WEEK 3 verification: access restrictions,
# permission removal, and staff deactivation
# Baseline: Docs/Haawks_Solution_Architecture_v2_5_1_Client_Review.pdf
#   §405  "Staff start with no client-file grant"
#   §407  "A deactivated account cannot access archived history"
#   §7    Leaver deactivation
#   §19.2 Suspension/reinstatement
#
# Requires: core-app :8080 + identity :8082 up with CURRENT code
#           (restart after any backend commit), P1 postgres as
#           psql client, .env.remote for shared-DB creds.
# Run:      bash scripts/week3-access-restrictions-e2e.sh
# ============================================================
set -u
cd "$(dirname "$0")/.."

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1

if [ -f .env.remote ]; then set -a; . ./.env.remote; set +a; fi
# DB access for the handful of checks that read Postgres directly. The team
# shared DB is remote (see .env.remote) — no Docker container needed.
#   1. Local psql binary, if one is installed
#   2. The one-file JDBC psql-substitute built at
#      $TMP/claude/pgcli/PgCli.class (postgresql driver from the gradle cache)
#   3. Docker psql client (legacy local-DB setup)
PSQL_BIN=""
for c in "C:/Program Files/PostgreSQL/18/bin/psql.exe" "C:/Program Files/PostgreSQL/16/bin/psql.exe" "C:/Program Files/PostgreSQL/15/bin/psql.exe"; do
  [ -f "$c" ] && PSQL_BIN="$c" && break
done
PGCLI=""
for c in "${TMPDIR:-$HOME/AppData/Local/Temp}/claude/pgcli" "$HOME/AppData/Local/Temp/claude/pgcli"; do
  [ -f "$c/PgCli.class" ] && PGCLI="$c" && break
done
PGJAR=""
[ -n "$PGCLI" ] && PGJAR=$(find "$HOME/.gradle/caches" -name "postgresql-42.*.jar" 2>/dev/null | grep -v sources | head -1)
PSQL() {
  if [ -n "$PSQL_BIN" ]; then
    PGPASSWORD="${REMOTE_PG_PASS:-postgres}" "$PSQL_BIN" -h "${REMOTE_PG_HOST:-localhost}" \
      "${REMOTE_PG_PORT:+-p $REMOTE_PG_PORT}" -U "${REMOTE_PG_USER:-postgres}" \
      -d "${REMOTE_PG_DB:-haawks}" -t -A -c "$1" 2>/dev/null
  elif [ -n "$PGCLI" ] && [ -n "$PGJAR" ]; then
    # Java classpaths need Windows-form paths, not Git-Bash /c/... form.
    local cp_cli cp_jar
    cp_cli=$(cygpath -w "$PGCLI" 2>/dev/null || echo "$PGCLI")
    cp_jar=$(cygpath -w "$PGJAR" 2>/dev/null || echo "$PGJAR")
    PG_HOST="${REMOTE_PG_HOST:-localhost}" PG_PORT="${REMOTE_PG_PORT:-5432}" \
    PG_USER="${REMOTE_PG_USER:-postgres}" PG_PASS="${REMOTE_PG_PASS:-postgres}" \
    PG_DB="${REMOTE_PG_DB:-haawks}" \
    java -cp "$cp_cli;$cp_jar" PgCli "$1" 2>/dev/null
  else
    docker exec -e PGPASSWORD="${REMOTE_PG_PASS:-postgres}" haawks-p1-postgres \
      psql -h "${REMOTE_PG_HOST:-localhost}" -U "${REMOTE_PG_USER:-postgres}" \
      -d "${REMOTE_PG_DB:-haawks}" -t -A -c "$1" 2>/dev/null
  fi
}

PASS=0; FAIL=0; GAP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
gap()  { GAP=$((GAP+1));  echo "  ⚠️  GAP   $1"; }
J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const v=JSON.parse(s)$1;process.stdout.write(v==null?'':String(v))}catch(e){process.stdout.write('')}})"; }
ROLE() { # $1=role-name $2=token → echoes role id
  curl -s "$CORE/team/roles" -H "Authorization: Bearer $2" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const a=JSON.parse(s);process.stdout.write((a.find(r=>r.name==='$1')||{}).id||'')}catch(e){process.stdout.write('')}})"
}

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
ADMIN="w3acc-$RUN@role.test"; APW="RoleAdmin#2026"
STAFF="w3acc-$RUN-staff@role.test"; SPW="StaffPw#2026"

echo
echo "══ S0 · SETUP — fresh firm, activated admin + one staff ══"
REG=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"W3 Access\",\"adminEmail\":\"$ADMIN\",\"adminPassword\":\"$APW\"}")
CODE=$(echo "$REG" | tail -1)
[ "$CODE" = "201" ] && ok "register → 201" || { bad "register → $CODE"; exit 1; }
FIRMID=$(echo "$REG" | head -1 | J '.firmId')
# register ignores the requested tenantId and provisions its own tenant.
# All DB-side checks must key off the firm's ACTUAL tenant_id, not $TENANT.
TENANT=$(PSQL "SELECT tenant_id::text FROM tenant_common.firms WHERE id='$FIRMID'")
[ ${#TENANT} -ge 30 ] && ok "resolved firm's actual tenant_id ($TENANT)" || bad "could not resolve tenant_id for firm $FIRMID"
TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
C=$(curl -s -X POST "$ID/auth/email-code" -H "Authorization: Bearer $TOKP" | J '.debugCode')
curl -s -o /dev/null -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $TOKP" \
  -H 'Content-Type: application/json' -d "{\"code\":\"$C\"}"
TOKA=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOKA} -gt 100 ] && ok "admin ACTIVE with token (firm $FIRMID)" || bad "admin activation failed"

# staff invite + activate
STAFF_ROLE=$(ROLE "STAFF" "$TOKA")
M=$(curl -s -X POST "$CORE/team/members" -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' -d "{\"email\":\"$STAFF\",\"roleId\":\"$STAFF_ROLE\"}")
SID=$(echo "$M" | J '.id')
[ -n "$SID" ] && ok "staff #1 invited (PENDING)" || { bad "staff invite failed: $M"; exit 1; }
curl -s -o /dev/null -X POST "$CORE/team/members/$SID/password" -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' -d "{\"password\":\"$SPW\"}"
ST=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$STAFF\",\"password\":\"$SPW\"}" | J '.accessToken')
SC=$(curl -s -X POST "$ID/auth/email-code" -H "Authorization: Bearer $ST" | J '.debugCode')
curl -s -o /dev/null -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $ST" \
  -H 'Content-Type: application/json' -d "{\"code\":\"$SC\"}"
STOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$STAFF\",\"password\":\"$SPW\"}" | J '.accessToken')
[ ${#STOK} -gt 100 ] && ok "staff #1 ACTIVE" || bad "staff activation failed"

# seed client party + client file
CPID=$(PSQL "INSERT INTO tenant_common.client_parties (id, tenant_id, firm_id, name) VALUES (gen_random_uuid(), '$TENANT', '$FIRMID', 'W3 Access Client') RETURNING id")
CFID=$(PSQL "INSERT INTO tenant_common.client_files (id, tenant_id, firm_id, client_id, matter_ref, name) VALUES (gen_random_uuid(), '$TENANT', '$FIRMID', '$CPID', 'W3-ACCESS-001', 'W3 Access Papers') RETURNING id")
[ ${#CFID} -ge 30 ] && ok "seeded client party + client file in DB" || bad "client file seed failed (CPID=$CPID)"

echo
echo "══ A1 · ACCESS RESTRICTION — role-level RBAC on new endpoints (§405) ══"
R=$(curl -s -o /dev/null -w "%{http_code}" "$CORE/team/members" -H "Authorization: Bearer $STOK")
[ "$R" = "403" ] && ok "staff GET /team/members → 403 (no user:manage)" || bad "staff team → $R (want 403)"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$CORE/grants" -H "Authorization: Bearer $STOK" \
  -H 'Content-Type: application/json' -d "{\"userId\":\"$SID\",\"clientFileId\":\"$CFID\"}")
[ "$R" = "403" ] && ok "staff POST /grants → 403 (no user:manage)" || bad "staff grants → $R (want 403)"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$CORE/team/members/$SID/deactivate" -H "Authorization: Bearer $STOK" \
  -H 'Content-Type: application/json' -d '{"reason":"hax"}')
[ "$R" = "403" ] && ok "staff cannot deactivate a member → 403" || bad "staff deactivate → $R (want 403)"

echo
echo "══ A2 · PERMISSION REMOVAL — revoke grant, access drops immediately ══"
STAFF_FILES=$(curl -s "$CORE/client-files" -H "Authorization: Bearer $STOK" | J '.length')
[ "$STAFF_FILES" = "0" ] && ok "staff with no grant sees 0 files (§405 baseline)" || bad "ungranted staff sees $STAFF_FILES files"
G1=$(curl -s -X POST "$CORE/grants" -H "Authorization: Bearer $TOKA" -H 'Content-Type: application/json' \
  -d "{\"userId\":\"$SID\",\"clientFileId\":\"$CFID\",\"permission\":\"read\"}")
GRANTID=$(echo "$G1" | J '.id')
[ ${#GRANTID} -ge 30 ] && ok "admin grants read" || bad "grant failed: $(echo $G1 | head -c 120)"
STAFF_FILES=$(curl -s "$CORE/client-files" -H "Authorization: Bearer $STOK" | J '.length')
[ "$STAFF_FILES" = "1" ] && ok "after grant: staff sees 1 file" || bad "post-grant list shows $STAFF_FILES"
R=$(curl -s -o /dev/null -w "%{http_code}" -X DELETE "$CORE/grants/$GRANTID" -H "Authorization: Bearer $TOKA")
[ "$R" = "204" ] && ok "revoke grant → 204" || bad "revoke → $R"
STAFF_FILES=$(curl -s "$CORE/client-files" -H "Authorization: Bearer $STOK" | J '.length')
[ "$STAFF_FILES" = "0" ] && ok "after removal: staff sees 0 files (permission removed, live)" || bad "post-removal shows $STAFF_FILES"

echo
echo "══ A3 · STAFF DEACTIVATION — immediate access cutoff (§407) ══"
G1=$(curl -s -X POST "$CORE/grants" -H "Authorization: Bearer $TOKA" -H 'Content-Type: application/json' \
  -d "{\"userId\":\"$SID\",\"clientFileId\":\"$CFID\",\"permission\":\"read\"}")
GRANTID=$(echo "$G1" | J '.id')
STAFF_FILES=$(curl -s "$CORE/client-files" -H "Authorization: Bearer $STOK" | J '.length')
[ "$STAFF_FILES" = "1" ] && ok "staff with grant sees 1 file (pre-deactivation baseline)" || bad "pre-deactivation shows $STAFF_FILES"
# ASCII-only reason: Git-Bash on Windows mangles a UTF-8 em-dash into a lone
# 0x97 byte, which Jackson rejects ("Invalid UTF-8 start byte").
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$CORE/team/members/$SID/deactivate" -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' -d '{"reason":"leaver - moved to competitor"}')
[ "$R" = "204" ] && ok "POST deactivate → 204 (status SUSPENDED)" || bad "deactivate → $R"
ST=$(PSQL "SELECT status FROM tenant_common.users WHERE id='$SID'")
[ "$ST" = "SUSPENDED" ] && ok "DB status = SUSPENDED" || bad "DB status '$ST'"
# same live token must now see 0 files (status checked per-call, not minted in JWT)
STAFF_FILES=$(curl -s "$CORE/client-files" -H "Authorization: Bearer $STOK" | J '.length')
[ "$STAFF_FILES" = "0" ] && ok "§407 — deactivated staff sees 0 files (same live token, immediate)" || bad "post-deactivation shows $STAFF_FILES (want 0)"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$STAFF\",\"password\":\"$SPW\"}")
[ "$R" = "409" ] && ok "deactivated staff login → 409 (distinct, auditable state)" || bad "login → $R (want 409)"

echo
echo "══ A4 · REINSTATEMENT — access restored (§19.2) ══"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$CORE/team/members/$SID/reinstate" -H "Authorization: Bearer $TOKA")
[ "$R" = "204" ] && ok "POST reinstate → 204" || bad "reinstate → $R"
ST=$(PSQL "SELECT status FROM tenant_common.users WHERE id='$SID'")
[ "$ST" = "ACTIVE" ] && ok "DB status back to ACTIVE" || bad "DB status '$ST'"
STOK_R=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$STAFF\",\"password\":\"$SPW\"}" | J '.accessToken')
[ ${#STOK_R} -gt 100 ] && ok "reinstated staff can log in again" || bad "post-reinstatement login failed"
STAFF_FILES=$(curl -s "$CORE/client-files" -H "Authorization: Bearer $STOK_R" | J '.length')
[ "$STAFF_FILES" = "1" ] && ok "grants auto-resumed (not deleted, only gated) — staff sees 1 file" || bad "post-reinstatement shows $STAFF_FILES"

echo
echo "══ A5 · AUDIT CHAIN — deactivation + reinstatement sealed ══"
DEACT=$(PSQL "SELECT count(*) FROM tenant_common.audit_events WHERE action='team.member_deactivated' AND tenant_id='$TENANT'")
REIN=$(PSQL "SELECT count(*) FROM tenant_common.audit_events WHERE action='team.member_reinstated' AND tenant_id='$TENANT'")
[ "$DEACT" -ge 1 ] && ok "deactivation sealed into audit chain ($DEACT events)" || bad "no team.member_deactivated events"
[ "$REIN" -ge 1 ] && ok "reinstatement sealed into audit chain ($REIN events)" || bad "no team.member_reinstated events"
# format:json — the DTO defaults to pdf, which is not implemented yet (400).
EV=$(curl -s -X POST "$CORE/evidence/export" -H "Authorization: Bearer $TOKA" -H 'Content-Type: application/json' -d '{"format":"json"}')
CHOK=$(echo "$EV" | J '.auditChain.chainOk')
[ "$CHOK" = "true" ] && ok "chain still verifies intact after deactivate/reinstate (chainOk=true)" || bad "chainOk=$CHOK"

echo
echo "══ A6 · AUTO-LOCK TIMER (§120 'set an auto-lock timer') ══"
GAL=$(curl -s -X GET "$ID/devices/auto-lock" -H "Authorization: Bearer $TOKA" | J '.autoLockMinutes')
[ "$GAL" = "0" ] && ok "GET /devices/auto-lock → default 0 (off)" || bad "default auto-lock '$GAL' (want 0)"
SAL=$(curl -s -X POST "$ID/devices/auto-lock" -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' -d '{"autoLockMinutes":15}' | J '.autoLockMinutes')
[ "$SAL" = "15" ] && ok "POST /devices/auto-lock → 15 persisted" || bad "POST auto-lock '$SAL' (want 15)"
SALC=$(curl -s -X POST "$ID/devices/auto-lock" -H "Authorization: Bearer $TOKA" \
  -H 'Content-Type: application/json' -d '{"autoLockMinutes":9999}' | J '.autoLockMinutes')
[ "$SALC" = "480" ] && ok "out-of-range clamped to 480 (8 h cap)" || bad "clamp '$SALC' (want 480)"
ALM=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.user.autoLockMinutes')
[ "$ALM" = "480" ] && ok "token payload carries user.autoLockMinutes (client enforces lock locally)" || bad "payload autoLock '$ALM' (want 480)"
ALAUD=$(PSQL "SELECT count(*) FROM tenant_common.audit_events WHERE action='user.auto_lock_set' AND tenant_id='$TENANT'")
[ "$ALAUD" -ge 1 ] && ok "auto-lock changes sealed into audit chain ($ALAUD events)" || bad "no user.auto_lock_set events"

echo
echo "════════════════════════════════════════════════"
echo "ACCESS RESTRICTIONS / DEACTIVATION — RESULT: ✅ $PASS passed · ❌ $FAIL failed · ⚠️  $GAP open-doc-items"
echo "════════════════════════════════════════════════"
[ "$FAIL" = "0" ]
