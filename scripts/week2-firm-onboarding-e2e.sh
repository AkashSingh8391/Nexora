#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — WEEK 2 verification: firm verification & onboarding
# Baseline: Docs/Haawks_Solution_Architecture_v2_5_1_Client_Review.pdf
#   §19.3 Firm activation and source access (verification journey,
#          states and exceptions)
#   §12   F1 firm verification + Q16-Q21 onboarding fields
#   §18   Sprint 2 scope ("Account, authentication, roles")
#
# Scoping note (from the doc itself): the System-Admin side of firm
# verification (approve/reject queue, further-evidence requests,
# M365 consent) lives in the Admin Service (§5 table, §18 Sprint 10)
# and is NOT in the P1 repo (identity + core only). This suite
# verifies the onboarding side that P1 owns, and records the
# admin-side items as gaps.
#
# Requires: core-app :8080 + identity :8082 up, P1 postgres container
#           as psql client, .env.remote for shared-DB credentials.
# Run:      bash scripts/week2-firm-onboarding-e2e.sh
# ============================================================
set -u
cd "$(dirname "$0")/.."

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1

if [ -f .env.remote ]; then set -a; . ./.env.remote; set +a; fi
PSQL() { docker exec -e PGPASSWORD="${REMOTE_PG_PASS:-postgres}" haawks-p1-postgres \
  psql -h "${REMOTE_PG_HOST:-localhost}" -U "${REMOTE_PG_USER:-postgres}" \
  -d "${REMOTE_PG_DB:-haawks}" -t -A -c "$1" 2>/dev/null; }

PASS=0; FAIL=0; GAP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
gap()  { GAP=$((GAP+1));  echo "  ⚠️  GAP   $1"; }
J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
FIRM_ADMIN="w2onb-$RUN@verify-onb.test"; FIRM_PW="OnbAdmin#2026"
AA="admin@haawks.test"; APW="Admin#2026"

echo
echo "══ O1 · ONBOARDING FIELDS — register with the full Q16-Q21 profile (doc §12) ══"
REG=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' -d "{
  \"tenantId\":\"$TENANT\",\"firmName\":\"Onboarding Verification & Co\",\"adminEmail\":\"$FIRM_ADMIN\",\"adminPassword\":\"$FIRM_PW\",
  \"companyNumber\":\"12934567\",\"city\":\"Test\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\",
  \"onboardingProfile\":{
    \"Trading name\":\"Onb Verify Co\",
    \"Registered address\":\"9 Verify Street\",
    \"Business email\":\"info@onbverify.test\",
    \"Phone\":\"+44 20 7000 1000\",
    \"Website\":\"www.onbverify.test\",
    \"Billing contact\":\"billing@onbverify.test\",
    \"AML supervisor\":\"ICAEW\",
    \"Membership / registration number\":\"AE765432\",
    \"Type of firm\":\"Limited company (Ltd)\",
    \"ACSP registration\":\"ACSP765432\",
    \"Full name\":\"Wendy Onboarding\",
    \"Job title\":\"Practice Manager\",
    \"Mobile number\":\"+44 7700 900000\",
    \"Number of staff\":\"4\",
    \"Approximate number of clients\":\"60\",
    \"services\":\"Annual accounts, Bookkeeping\",
    \"__proto__pollution\":\"injected\",
    \"Malicious extra field\":\"should be dropped by the whitelist\"
  }}")
CODE=$(echo "$REG" | tail -1); BODY=$(echo "$REG" | head -1)
[ "$CODE" = "201" ] && ok "register → 201 (firm + admin + full profile accepted)" || bad "register → $CODE: $(echo $BODY | head -c 150)"
FIRMID=$(echo "$BODY" | J '.firmId')

echo
echo "══ O2 · PROFILE PERSISTENCE — whitelist filter + JSONB storage (doc §12 Q16-Q21) ══"
PROF=$(PSQL "SELECT onboarding_profile FROM tenant_common.firms WHERE id='$FIRMID'")
# JSONB renders with a space after ':' — match on the key, not the exact "key":"value".
echo "$PROF" | grep -q "AML supervisor" && ok "AML supervisor recorded in profile JSONB" || bad "AML supervisor missing: $PROF"
echo "$PROF" | grep -q "Type of firm" && ok "firm type recorded (Ltd → Companies House applies)" || bad "firm type missing"
COMP=$(PSQL "SELECT company_number FROM tenant_common.firms WHERE id='$FIRMID'")
[ "$COMP" = "12934567" ] && ok "Companies House number persisted on the firm" || bad "company_number='$COMP' (want 12934567)"
echo "$PROF" | grep -q "Malicious extra field" && bad "whitelist FAILED — unknown field persisted" || ok "whitelist holds: unknown keys dropped (only §12 fields stored)"
echo "$PROF" | grep -q "__proto__pollution" && bad "proto-pollution key persisted" || ok "no __proto__/injection keys persisted"
FN=$(PSQL "SELECT first_name||' '||coalesce(last_name,'') FROM tenant_common.users WHERE email='$FIRM_ADMIN'")
[ "$FN" = "Wendy Onboarding" ] && ok "admin name parsed from profile → user first/last name" || bad "user name parse: '$FN'"

echo
echo "══ O3 · PENDING LIFE — doc: 'Pending firms can prepare their profile, invite staff' ══"
ST=$(PSQL "SELECT status FROM tenant_common.users WHERE email='$FIRM_ADMIN'")
[ "$ST" = "PENDING" ] && ok "new admin is PENDING (verification not yet complete)" || bad "status='$ST' expected PENDING"
TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$FIRM_ADMIN\",\"password\":\"$FIRM_PW\"}" | J '.accessToken')
[ ${#TOKP} -gt 100 ] && ok "PENDING admin can sign in and work (profile prep while in queue)" || bad "pending login failed"
ROLE=$(curl -s "$CORE/team/roles" -H "Authorization: Bearer $TOKP" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const a=JSON.parse(s);process.stdout.write((a[0]&&a[0].id)||'')}catch(e){process.stdout.write('')}})")
R=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$CORE/team/members" -H "Authorization: Bearer $TOKP" -H 'Content-Type: application/json' \
  -d "{\"email\":\"w2onb-$RUN-staff@verify-onb.test\",\"roleId\":\"$ROLE\"}")
[ "$R" = "201" ] && ok "PENDING firm can invite staff (201) — matches doc §19.3" || bad "staff invite → $R (want 201, roleId was '$ROLE')"

echo
echo "══ O4 · ACTIVATION — email-code flips PENDING → ACTIVE (doc §12 lifecycle) ══"
C=$(curl -s -X POST "$ID/auth/email-code" -H "Authorization: Bearer $TOKP" | J '.debugCode')
[ -n "$C" ] && ok "activation code issued" || bad "email-code failed"
curl -s -o /dev/null -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $TOKP" -H 'Content-Type: application/json' -d "{\"code\":\"$C\"}"
ST=$(PSQL "SELECT status FROM tenant_common.users WHERE email='$FIRM_ADMIN'")
[ "$ST" = "ACTIVE" ] && ok "verify-email → status ACTIVE in DB" || bad "status now '$ST' (want ACTIVE)"

echo
echo "══ O5 · FIRM ISOLATION — onboarding data is firm-scoped (doc §7: no cross-tenant reads) ══"
TOKA=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$AA\",\"password\":\"$APW\"}" | J '.accessToken')
R=$(curl -s -o /dev/null -w "%{http_code}" "$CORE/firms/$FIRMID" -H "Authorization: Bearer $TOKA")
[ "$R" = "403" ] || [ "$R" = "404" ] && ok "Firm A reading Firm B's firm → $R (denied/not found, no leak)" || bad "cross-tenant firm read → $R (want 403/404)"
MEMS=$(curl -s "$CORE/team/members" -H "Authorization: Bearer $TOKP" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s).map(m=>m.email).join(','))}catch(e){process.stdout.write('ERR')}})")
echo "$MEMS" | grep -q "$FIRM_ADMIN" && ! echo "$MEMS" | grep -q "$AA" && ok "new firm's team roster is its own: $MEMS" || bad "team roster leaked: $MEMS"

echo
echo "══ O6 · WEB — onboarding wizard renders the §12 field set ══"
HTTP=$(curl -s -o /dev/null -w "%{http_code}" --max-time 4 http://localhost:5173/register)
[ "$HTTP" = "200" ] && ok "GET /register → 200 (wizard route served)" || bad "/register → $HTTP"
JS=$(curl -s --max-time 4 http://localhost:5173/register)
BUNDLE=$(curl -s --max-time 4 "http://localhost:5173/src/features/onboarding/Onboarding.tsx" | grep -c "AML supervisor")
[ "$BUNDLE" -ge 1 ] && ok "served Onboarding.tsx carries the 'AML supervisor' field (Q16-Q21 set)" || bad "served wizard missing AML field"

echo
echo "══ O7 · DOC-MANDATED, NOT YET IN P1 (admin-side of firm verification) ══"
gap "verification queue: pending→under review→approved/rejected with System Admin actions (request further evidence, approve-with-notice, reject-with-reason) — doc §19.3; lives in the Admin Service (§5, Sprint 10), not built in P1"
gap "Terms/AUP/DPA acceptance not recorded — doc F1 'Record the accepting actor, policy version and time for Terms, AUP and DPA; re-request on policy change'. The wizard has a consent checkbox but nothing persists it server-side"
gap "Firm Admin MFA (doc F1 'Firm Admin MFA is compulsory') — also flagged in the week-2 auth verification"
gap "Microsoft 365 consent at onboarding (doc F1) — connector work (Sprint 5) provides the adapters; onboarding consent step not wired"

echo
echo "════════════════════════════════════════════════"
echo "FIRM VERIFICATION & ONBOARDING — RESULT: ✅ $PASS passed · ❌ $FAIL failed · ⚠️  $GAP doc-gaps"
echo "════════════════════════════════════════════════"
[ "$FAIL" = "0" ]
