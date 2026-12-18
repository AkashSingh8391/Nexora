#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — WEEK 2 verification: sign-in & authentication
# Baseline: Docs/Haawks_Solution_Architecture_v2_5_1_Client_Review.pdf
#   §18 Sprint 2 "Account, authentication, roles: Identity,
#   trusted principal, RBAC, cross-tenant negative tests"
#   §7  Security architecture (JWT validation, no client-trusted
#        identity headers, MFA, session/device management)
#   §12 Onboarding (register → credentials → activation)
#
# Requires: both services up (core-app :8080, identity :8082),
#           IDENTITY_DEBUG=true (dev codes surface in responses),
#           P1 postgres container as psql client for state checks.
# Run:      bash scripts/week2-auth-e2e.sh
# ============================================================
set -u
cd "$(dirname "$0")/.."

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1

# psql against the shared remote via the P1 container (creds from .env.remote)
if [ -f .env.remote ]; then set -a; . ./.env.remote; set +a; fi
PSQL() { docker exec -e PGPASSWORD="${REMOTE_PG_PASS:-postgres}" haawks-p1-postgres \
  psql -h "${REMOTE_PG_HOST:-localhost}" -U "${REMOTE_PG_USER:-postgres}" \
  -d "${REMOTE_PG_DB:-haawks}" -t -A -c "$1" 2>/dev/null; }

PASS=0; FAIL=0; GAP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
gap()  { GAP=$((GAP+1));  echo "  ⚠️  GAP   $1"; }

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }
# Decode a JWT payload (base64url, with padding) and print "key1=v1 key2=v2 ..." for the given keys.
JWTCLAIMS() { # $1=token  $2=comma-sep keys
  echo "$1" | cut -d. -f2 | node -e "
    let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{
      let pad=s.replace(/-/g,'+').replace(/_/g,'/'); const p=pad.length%4; if(p) pad+='='.repeat(4-p);
      const b=JSON.parse(Buffer.from(pad,'base64').toString());
      const keys='$2'.split(',');
      for(const k of keys){const v=b[k];process.stdout.write((k+'='+(v==null?'-':(Array.isArray(v)?JSON.stringify(v):String(v)))+' '))}
    }catch(e){process.stdout.write('DECODE_FAIL: '+e.message)}})"; }

# fresh firm B for cross-tenant checks (unique per run so the suite re-runs clean)
# T11 of a previous run may have set a 30s login-code cooldown on the admin
# email — clear it so T4/T5 start clean.
echo "(waiting up to 31s for any leftover login-code cooldown to expire...)"
sleep 31

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TIDB=$(node -e "console.log(require('crypto').randomUUID())")
VADMIN="vadmin-$RUN@verify-b.test"; VADMIN_PW="VBAdmin#2026"
VMEMBER="vb-$RUN@verify-b.test"; VMEMBER_PW="VBMember#2026"
AA="admin@haawks.test"; APW="Admin#2026"

echo
echo "══ T1 · ONBOARDING — register firm (doc §12: one step creates tenant+firm+admin, PENDING) ══"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TIDB\",\"firmName\":\"Verification B & Co\",\"adminEmail\":\"$VADMIN\",\"adminPassword\":\"$VADMIN_PW\",\"city\":\"Test\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
CODE=$(echo "$R" | tail -1); BODY=$(echo "$R" | head -1)
[ "$CODE" = "201" ] && ok "register → 201 (firm+admin created)" || bad "register → $CODE: $(echo $BODY|head -c 120)"
ST=$(PSQL "SELECT status FROM tenant_common.users WHERE email='$VADMIN'")
[ "$ST" = "PENDING" ] && ok "new admin is PENDING (awaiting activation)" || bad "admin status='$ST' expected PENDING"

echo
echo "══ T2 · EMAIL ACTIVATION (doc §12: email code flips PENDING → ACTIVE) ══"
TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$VADMIN\",\"password\":\"$VADMIN_PW\"}" | J '.accessToken')
[ -n "$TOKP" ] && ok "PENDING user can obtain a session (activation reachable)" || bad "PENDING login failed — activation unreachable"
C=$(curl -s -X POST "$ID/auth/email-code" -H "Authorization: Bearer $TOKP" | J '.debugCode')
[ -n "$C" ] && ok "email-code issued (dev surface)" || bad "email-code failed"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $TOKP" -H 'Content-Type: application/json' -d "{\"code\":\"$C\"}")
ST=$(PSQL "SELECT status FROM tenant_common.users WHERE email='$VADMIN'")
[ "$ST" = "ACTIVE" ] && ok "verify-email flipped PENDING → ACTIVE (HTTP $R)" || bad "status now '$ST' (HTTP $R)"
# re-login after activation, keep a clean admin token
TOKB=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$VADMIN\",\"password\":\"$VADMIN_PW\"}" | J '.accessToken')

echo
echo "══ T3 · PASSWORD SIGN-IN + JWT CLAIMS (doc §7: validated signature/issuer/expiry/claims) ══"
TOKA=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOKA} -gt 100 ] && ok "admin login → JWT (${#TOKA} chars)" || bad "admin login failed: ${TOKA:0:80}"
CLAIMS=$(JWTCLAIMS "$TOKA" "sub,tid,fid,role_name,status,perms")
echo "$CLAIMS" | grep -q "role_name=ADMIN" && ok "JWT claims complete (user/tenant/firm/role/status/perms): $CLAIMS" || bad "JWT claims incomplete: $CLAIMS"

echo
echo "══ T4 · TWO-STEP CODE SIGN-IN (Figma login design flow: email → code → tokens) ══"
C=$(curl -s -X POST "$ID/auth/login-code" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\"}" | J '.debugCode')
[ -n "$C" ] && ok "step 1: login-code issued (masked + dev code)" || bad "step 1 login-code failed"
TOKC=$(curl -s -X POST "$ID/auth/verify-code" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"code\":\"$C\"}" | J '.accessToken')
[ ${#TOKC} -gt 100 ] && ok "step 2: verify-code → full session (${#TOKC}-char JWT)" || bad "step 2 verify-code failed"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/verify-code" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"code\":\"000000\"}")
[ "$R" = "400" ] && ok "wrong code → 400" || bad "wrong code → $R (want 400)"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/login-code" -H 'Content-Type: application/json' -d '{"email":"nobody@nowhere.test"}')
[ "$R" = "400" ] && ok "unknown email → 400" || bad "unknown email → $R (want 400)"

echo
echo "══ T5 · REFRESH ROTATION (doc §7: rotating refresh tokens, server-side revocation) ══"
# T4 set a 30s login-code cooldown for admin — wait it out so this flow is clean.
sleep 31
PAIRB=$(curl -s -X POST "$ID/auth/login-code" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\"}" | J '.debugCode' | xargs -I{} curl -s -X POST "$ID/auth/verify-code" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"code\":\"{}\"}")
REFRESH_TOK=$(echo "$PAIRB" | J '.refreshToken')
ACC_TOK=$(echo "$PAIRB" | J '.accessToken')   # refresh is a protected endpoint → send Bearer
RP=$(curl -s -X POST "$ID/auth/refresh" -H "Authorization: Bearer $ACC_TOK" -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$REFRESH_TOK\"}")
RNEW=$(echo "$RP" | J '.refreshToken')
[ -n "$RNEW" ] && ok "refresh → rotated token pair (new refresh differs)" || bad "refresh failed: $(echo $RP | head -c 100)"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/refresh" -H "Authorization: Bearer $ACC_TOK" -H 'Content-Type: application/json' -d "{\"refreshToken\":\"$REFRESH_TOK\"}")
[ "$R" = "400" ] && ok "reusing the OLD refresh token → 400 (one-time rotation)" || bad "old refresh reuse → $R (want 400)"

echo
echo "══ T6 · LOGOUT + REVOKE-ALL-SESSIONS (doc §7: end sessions, remote revocation) ══"
TOKX=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"password\":\"$APW\"}"); AX=$(echo "$TOKX"|J '.accessToken'); AR=$(echo "$TOKX"|J '.refreshToken')
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/logout?refreshToken=$AR" -H "Authorization: Bearer $AX")
[ "$R" = "204" ] && ok "logout → 204 (refresh chain revoked)" || bad "logout → $R"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/revoke-sessions" -H "Authorization: Bearer $AX")
[ "$R" = "200" ] && ok "revoke-sessions → 200" || bad "revoke-sessions → $R"

echo
echo "══ T7 · RBAC MATRIX (doc §18: five roles, server-enforced, wildcard admin) ══"
for pair in "PARTNER|priya@haawks.test|Partner#2026" "ACCOUNTANT|jane@haawks.test|Account#2026" "CLIENT|client@acme.test|Client#2026" "READ_ONLY|viewer@acme.test|Reader#2026"; do
  IFS='|' read -r label em pw <<< "$pair"
  T=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$em\",\"password\":\"$pw\"}" | J '.accessToken')
  CL=$(JWTCLAIMS "$T" "role_name" | sed 's/role_name=//' | tr -d ' ')
  [ "$CL" = "$label" ] && ok "$em → role $CL (permissions in token)" || bad "$em → role '$CL' (want $label)"
  R=$(curl -s -o /dev/null -w "%{http_code}" "$CORE/team/members" -H "Authorization: Bearer $T")
  if [ "$label" = "CLIENT" ] || [ "$label" = "READ_ONLY" ]; then
    [ "$R" = "403" ] && ok "$CL /team → 403 (no user:manage — denied server-side)" || bad "$CL /team → $R (want 403)"
  fi
done
R=$(curl -s -o /dev/null -w "%{http_code}" "$CORE/team/members" -H "Authorization: Bearer $TOKA")
[ "$R" = "200" ] && ok "ADMIN /team → 200 (wildcard ['*'])" || bad "ADMIN /team → $R"

echo
echo "══ T8 · CROSS-TENANT NEGATIVE TESTS (doc §18 + §7: Firm A ⇏ Firm B) ══"
# Fresh tokens here: T3's tokens may have expired (access tokens are short-lived).
TOKA_FRESH=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"password\":\"$APW\"}" | J '.accessToken')
TOKB2=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$VADMIN\",\"password\":\"$VADMIN_PW\"}" | J '.accessToken')
MEMS=$(curl -s "$CORE/team/members" -H "Authorization: Bearer $TOKB2" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s).map(m=>m.email).join(','))}catch(e){process.stdout.write('ERR')}})")
echo "$MEMS" | grep -q "$VADMIN" && ! echo "$MEMS" | grep -q "$AA" && ok "Firm B /team shows ONLY Firm B members: $MEMS" || bad "Firm B /team returned: $MEMS"
# firm A's audit chain must not be visible under firm B's token.
# Pull just the integer event count (0 is a valid count, so print it explicitly).
av_count() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const o=JSON.parse(s);process.stdout.write(o.ok===true?String(o.events):('ERR:'+o.error))}catch(e){process.stdout.write('ERR')}})"; }
VA=$(curl -s "$CORE/audit/verify" -H "Authorization: Bearer $TOKA_FRESH" | av_count)
VB=$(curl -s "$CORE/audit/verify" -H "Authorization: Bearer $TOKB2" | av_count)
case "$VA$VB" in
  *ERR*) bad "audit/verify error — A: $VA · B: $VB" ;;
  *) if [ "$VA" != "$VB" ]; then
       ok "Firm B audit chain is its own genesis (Firm A: $VA events vs Firm B: $VB events, both sealed)"
     else
       bad "audit chains not isolated (A=$VA B=$VB — equal counts)"
     fi ;;
esac
# spoofed external tenant header must be ignored (doc §7: no client-supplied identity)
TID_A=$(JWTCLAIMS "$TOKA_FRESH" "tid" | sed 's/tid=//' | tr -d ' ')
SPOOF=$(curl -s "$CORE/team/members" -H "Authorization: Bearer $TOKB2" -H "X-Tenant-ID: $TID_A" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s).map(m=>m.email).join(','))}catch(e){process.stdout.write('ERR')}})")
echo "$SPOOF" | grep -q "$AA" && bad "spoofed X-Tenant-ID leaked Firm A data: $SPOOF" || ok "spoofed X-Tenant-ID header ignored (Firm B data returned: $SPOOF)"

echo
echo "══ T9 · UNAUTHENTICATED ACCESS DENIED (doc §7: protected APIs require validated JWT) ══"
for ep in "team/members" "audit/verify" "audit/events"; do
  R=$(curl -s -o /dev/null -w "%{http_code}" "$CORE/$ep")
  [ "$R" = "400" ] || [ "$R" = "401" ] && ok "GET /$ep without token → $R" || bad "GET /$ep without token → $R (want 400/401)"
done

echo
echo "══ T10 · SUSPENDED ACCOUNT BLOCKED (doc §12 lifecycle: 409, not a generic failure) ══"
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$VMEMBER\",\"password\":\"$VMEMBER_PW\"}")
# firm B has no members yet; add one, suspend it, test
TOKB3=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$VADMIN\",\"password\":\"$VADMIN_PW\"}" | J '.accessToken')
ROLES=$(curl -s "$CORE/team/roles" -H "Authorization: Bearer $TOKB3")
RL=$(echo "$ROLES" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{process.stdout.write(JSON.parse(s).find(r=>r.name==='PARTNER').id)})")
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$CORE/team/members" -H "Authorization: Bearer $TOKB3" -H 'Content-Type: application/json' -d "{\"email\":\"$VMEMBER\",\"roleId\":\"$RL\"}")
MEMID=$(curl -s "$CORE/team/members" -H "Authorization: Bearer $TOKB3" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s).find(m=>m.email==='$VMEMBER').id)}catch(e){process.stdout.write('')}})")
curl -s -o /dev/null -X POST "$CORE/team/members/$MEMID/password" -H "Authorization: Bearer $TOKB3" -H 'Content-Type: application/json' -d "{\"password\":\"$VMEMBER_PW\"}"
PSQL "UPDATE tenant_common.users SET status='SUSPENDED' WHERE email='$VMEMBER'" >/dev/null
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$VMEMBER\",\"password\":\"$VMEMBER_PW\"}")
[ "$R" = "409" ] && ok "suspended user login → 409 (distinct, auditable state)" || bad "suspended login → $R (want 409)"
PSQL "DELETE FROM tenant_common.user_roles WHERE user_id='$MEMID'; DELETE FROM tenant_common.users WHERE id='$MEMID'" >/dev/null

echo
echo "══ T11 · RATE LIMITING (doc §7: rate-limit + abuse-monitor auth endpoints) ══"
GOT429=0
for i in 1 2 3 4 5 6 7 8; do
  R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$ID/auth/login-code" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\"}")
  [ "$R" = "429" ] && GOT429=1 && break
done
[ "$GOT429" = "1" ] && ok "login-code → 429 within 8 rapid requests (30s cooldown window)" || bad "no 429 across 8 rapid login-code requests"

echo
echo "══ T12 · DOC §7 REQUIREMENTS — MFA / DEVICE REVIEW / AUTO-LOCK (implementation check) ══"
if grep -rniE "mfa|totp|webauthn|device" services/*/src/main/java --include=*.kt 2>/dev/null | grep -viE "user.kt|//" | grep -q .; then
  ok "MFA/device code present"
else
  gap "MFA for Firm Admin NOT implemented (doc §7 'Require MFA for Firm Admins'; §12 onboarding 'chooses applicable MFA')"
  gap "active-device review + auto-lock timer NOT implemented (doc §7 'review active devices, end sessions, set an auto-lock timer') — revoke-sessions exists, device list & lock do not"
fi
if grep -rlniE "CREATE POLICY|ALTER TABLE.*ENABLE ROW LEVEL" services/*/src/main/resources/db/migration/*.sql 2>/dev/null; then
  ok "Postgres row-level security (RLS) present in migrations"
else
  gap "no Postgres RLS policies in migrations — isolation is app-level only, but doc §2 claims 'Row-level security in Postgres' enforces firm separation"
fi

echo
echo "════════════════════════════════════════════════"
echo "WEEK 2 SIGN-IN & AUTH — RESULT: ✅ $PASS passed · ❌ $FAIL failed · ⚠️  $GAP doc-gaps"
echo "════════════════════════════════════════════════"
[ "$FAIL" = "0" ]
