#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — provision a STABLE set of test accounts, one
# per system role, all in a single firm you can sign into and
# test role-based access against.
#
# Idempotent: safe to re-run. Existing users are detected and
# (if still PENDING) finished-activated rather than duplicated.
#
# Requires: core-app :8080 + identity :8082 running against the
# shared DB (or local P1). Run:
#   bash scripts/provision-test-roles.sh
#
# State is kept in scripts/.test-roles-state (gitignored) so a
# re-run reuses the same firm instead of creating a new one.
# ============================================================
set -u
cd "$(dirname "$0")/.."

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
STATE=.test-roles-state

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const v=JSON.parse(s)$1;process.stdout.write(v==null?'':String(v))}catch(e){process.stdout.write('')}})"; }

# ── Fixed test credentials (one per system role) ─────────────────────────────
# FIRM_ADMIN is the firm's owner (created by /register). The other five are
# invited into that firm as members with the matching system role.
declare -A EMAIL=(
  [FIRM_ADMIN]="owner@haawks.test"
  [STAFF]="staff@haawks.test"
  [PARTNER]="partner@haawks.test"
  [ACCOUNTANT]="accountant@haawks.test"
  [CLIENT]="client@haawks.test"
  [READ_ONLY]="readonly@haawks.test"
)
declare -A PASS=(
  [FIRM_ADMIN]="HaawksAdmin#2026"
  [STAFF]="HaawksStaff#2026"
  [PARTNER]="HaawksPartner#2026"
  [ACCOUNTANT]="HaawksAccountant#2026"
  [CLIENT]="HaawksClient#2026"
  [READ_ONLY]="HaawksReadOnly#2026"
)
ROLES="FIRM_ADMIN STAFF PARTNER ACCOUNTANT CLIENT READ_ONLY"

echo
echo "══ Provisioning one stable test firm with a user per role ══"

# ── Admin (FIRM_ADMIN): register the firm once, then reuse it ────────────────
if [ -s "$STATE" ] && grep -q '^FIRMID=' "$STATE"; then
  . "$STATE"
  echo "Reusing existing test firm ($FIRMID) from $STATE"
else
  echo "Registering fresh test firm as ${EMAIL[FIRM_ADMIN]} ..."
  TENANTID=$(node -e "console.log(require('crypto').randomUUID())")
  REG=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
    -d "{\"tenantId\":\"$TENANTID\",\"firmName\":\"Haawks Test Firm\",\"adminEmail\":\"${EMAIL[FIRM_ADMIN]}\",\"adminPassword\":\"${PASS[FIRM_ADMIN]}\"}")
  CODE=$(echo "$REG" | tail -1)
  [ "$CODE" = "201" ] || { echo "  ❌ register failed → $CODE: $(echo "$REG" | head -1 | head -c 200)"; exit 1; }
  FIRMID=$(echo "$REG" | head -1 | J '.firmId')
  { echo "TENANTID=$TENANTID"; echo "FIRMID=$FIRMID"; } > "$STATE"
  echo "Test firm created: $FIRMID (tenant $TENANTID)"
fi

# activate admin (idempotent: verify-email 404/400 if already active is fine)
admin_active() {
  local T C
  T=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"${EMAIL[FIRM_ADMIN]}\",\"password\":\"${PASS[FIRM_ADMIN]}\"}" | J '.accessToken')
  [ ${#T} -gt 100 ] || return 1
  C=$(curl -s -X POST "$ID/auth/email-code" -H "Authorization: Bearer $T" | J '.debugCode')
  [ -n "$C" ] && curl -s -o /dev/null -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $T" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$C\"}"
  T=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"${EMAIL[FIRM_ADMIN]}\",\"password\":\"${PASS[FIRM_ADMIN]}\"}" | J '.accessToken')
  [ ${#T} -gt 100 ]
}
admin_active && TOKA=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"${EMAIL[FIRM_ADMIN]}\",\"password\":\"${PASS[FIRM_ADMIN]}\"}" | J '.accessToken') || { echo "  ❌ could not activate admin"; exit 1; }
echo "  ✅ admin active, token ready"

# member-activation helper: invite (if new) → set password → activate
ROLE_IDS=$(curl -s "$CORE/team/roles" -H "Authorization: Bearer $TOKA")
role_id() { echo "$ROLE_IDS" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const a=JSON.parse(s);process.stdout.write((a.find(r=>r.name==='$1')||{}).id||'')}catch(e){process.stdout.write('')}})"; }

activate_member() { # $1=role-name
  local r="$1" email="${EMAIL[$r]}" pw="${PASS[$r]}" rid uid
  rid=$(role_id "$r")
  [ -n "$rid" ] || { echo "  ❌ $r role not found in catalog"; return 1; }

  # Is this email already a member of the firm?
  local existing; existing=$(curl -s "$CORE/team/members" -H "Authorization: Bearer $TOKA" \
    | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const a=JSON.parse(s);const m=a.find(x=>x.email==='$email');process.stdout.write(m?m.status:'')}catch(e){process.stdout.write('')}})")

  if [ -z "$existing" ]; then
    uid=$(curl -s -X POST "$CORE/team/members" -H "Authorization: Bearer $TOKA" \
      -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"roleId\":\"$rid\"}" | J '.id')
    [ -n "$uid" ] || { echo "  ❌ $r invite failed"; return 1; }
    curl -s -o /dev/null -X POST "$CORE/team/members/$uid/password" -H "Authorization: Bearer $TOKA" \
      -H 'Content-Type: application/json' -d "{\"password\":\"$pw\"}"
  else
    echo "  $email already present (status $existing)"
  fi

  # finish activation (login as PENDING → email-code → verify → re-login)
  local T C
  T=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$email\",\"password\":\"$pw\"}" | J '.accessToken')
  [ ${#T} -gt 100 ] || { echo "  ❌ $r login failed (no token)"; return 1; }
  C=$(curl -s -X POST "$ID/auth/email-code" -H "Authorization: Bearer $T" | J '.debugCode')
  [ -n "$C" ] && curl -s -o /dev/null -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $T" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$C\"}"
  T=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$email\",\"password\":\"$pw\"}" | J '.accessToken')
  if [ ${#T} -gt 100 ]; then echo "  ✅ $r ready: $email"; else echo "  ❌ $r activation failed"; return 1; fi
}

for r in STAFF PARTNER ACCOUNTANT CLIENT READ_ONLY; do
  activate_member "$r"
done

echo
echo "═══════════════════════════════════════════════════════════════"
echo "  TEST FIRM: $FIRMID"
echo "  Sign in at :8082 — one user per role:"
echo "  ─────────────────────────────────────────────────────────────"
printf "  %-11s  %-26s  %s\n" "ROLE" "EMAIL" "PASSWORD"
for r in $ROLES; do
  printf "  %-11s  %-26s  %s\n" "$r" "${EMAIL[$r]}" "${PASS[$r]}"
done
echo "═══════════════════════════════════════════════════════════════"
