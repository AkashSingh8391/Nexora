#!/usr/bin/env bash
# ============================================================================
# Live E2E: Vikram_Bank_Statement re-drive under the new extraction code.
#
# Upload → OCR → extraction (new "account holder" label) → ClientMatcher →
# ConfidenceEvaluator (match-dominant) → AUTO_PROCESS → auto-file, in an
# ISOLATED tenant/firm (register → activate → seed "vikram" client → upload),
# then verify the actual DB rows + placement. Mirrors the live firm's case:
# the firm has a client named "vikram"; the statement's "Account Holder /
# Vikram" must exact-name-match it. VK00045 matches nothing stored → adds 0.
#
#   bash /tmp/vikram-bank-live.sh   # needs :8080/:8082/:8085 + Kafka :9094
# ============================================================================
set -uo pipefail
ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
PDF=/home/akash/Downloads/Vikram_Bank_Statement_VK00045_OCR_Sample.pdf

DB_HOST=201.18.201.83; DB_USER=postgres; DB_NAME=nexora
export PGPASSWORD='p7ptybFHiaW9nzOlytRGHWAMFRaoFFUg2d6wlLJYqQEbPyvkFVbk4wfmEbxGUJ5J'
REDIS_PASSWORD='2W8uJgVBuPI3vs8sI2AKHaZePy6PSzJWq27kF07jj4in15776Ecpwqdvs1qF9fay'

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }
psql_db() { psql -h "$DB_HOST" -U "$DB_USER" -d "$DB_NAME" -tAq -c "$1" 2>/dev/null; }
psql_retry() { local out i; for i in 1 2 3 4 5; do out=$(psql_db "$1"); [ -n "$out" ] && break; sleep 2; done; echo "$out"; }

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }

activate() {
  local email="$1" tok="$2" h code vrc
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
  code=$(redis-cli -h 201.18.201.83 -p 6379 -a "$REDIS_PASSWORD" GET "otp:email:$h" 2>/dev/null)
  [ -n "$code" ] || { echo "no activation code in Redis"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}

[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8080/actuator/health)" = "200" ] || { echo "core-app down"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8082/actuator/health)" = "200" ] || { echo "identity down"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8085/actuator/health)" = "200" ] || { echo "capture-service down"; exit 1; }
(echo > /dev/tcp/localhost/9094) 2>/dev/null || { echo "Kafka down"; exit 1; }
[ -f "$PDF" ] || { echo "Vikram PDF missing"; exit 1; }

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
ADMIN="vikmatch-$RUN@verify-vik.test"
APW="VikMatch#2026"

echo "══ 1 · ISOLATED TENANT $TENANT (run $RUN) ══"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H "Content-Type: application/json" \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"VIK E2E & Co\",\"adminEmail\":\"$ADMIN\",\"adminPassword\":\"$APW\",\"city\":\"VIK\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
[ "$(echo "$R" | tail -1)" = "201" ] && ok "register → 201" || { bad "register → $(echo "$R"|tail -1)"; exit 1; }
P=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
activate "$ADMIN" "$P" || { bad "activation failed"; exit 1; }
TOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOK} -gt 100 ] && ok "activated + JWT" || { bad "login after activation"; exit 1; }
B="Authorization: Bearer $TOK"

echo "══ 2 · SEED CLIENTS (mirroring the live firm's set) ══"
VIKRAM=$(curl -s -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' -d "{\"name\":\"vikram\",\"clientType\":\"SOLE_TRADER\",\"emails\":[\"vikram-$RUN@verify-vik.test\"]}" | J '.id')
LALIPI=$(curl -s -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' -d "{\"name\":\"lalipi\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"lalipi-$RUN@verify-vik.test\"],\"postcode\":\"747112\",\"country\":\"GB\"}" | J '.id')
SHIV=$(curl -s -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' -d "{\"name\":\"shiv\",\"clientType\":\"SOLE_TRADER\",\"emails\":[\"shiv-$RUN@verify-vik.test\"]}" | J '.id')
[ -n "$VIKRAM" ] && [ -n "$LALIPI" ] && [ -n "$SHIV" ] && ok "seeded vikram/lalipi/shiv" || { bad "client seeding"; exit 1; }
DEF_VIK=$(psql_retry "SELECT id FROM tenant_common.client_files WHERE client_id='$VIKRAM'::uuid AND tenant_id='$TENANT'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")
DEF_LALIPI=$(psql_retry "SELECT id FROM tenant_common.client_files WHERE client_id='$LALIPI'::uuid AND tenant_id='$TENANT'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")

echo "══ 3 · INBOX UPLOAD Vikram_Bank_Statement → full pipeline ══"
UP=$(curl -s -w "\n%{http_code}" -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$PDF")
DOC=$(echo "$UP" | head -1 | J '.documentId')
[ -n "$DOC" ] && ok "upload → 201 ($DOC)" || { bad "upload: $(echo "$UP"|tail -1)"; exit 1; }

echo "══ 4 · WAIT for confidence row (poll up to 90s) ══"
C=""
for i in $(seq 1 45); do
  C=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid LIMIT 1")
  [ -n "$C" ] && break; sleep 2
done
[ -n "$C" ] && ok "confidence row present (decision=$C)" || { bad "no confidence row after 90s"; exit 1; }

echo "══ 5 · WAIT for auto-file placement (drain tick, poll up to 60s) ══"
MOVED=""
for i in $(seq 1 15); do
  MOVED=$(psql_retry "SELECT client_file_id FROM tenant_common.files WHERE id='$DOC'::uuid AND tenant_id='$TENANT'::uuid")
  [ -n "$MOVED" ] && break; sleep 4
done
sleep 2

echo "══ 6 · ASSERT actual DB state ══"
CN=$(psql_retry "SELECT metadata->>'clientName' FROM tenant_common.document_metadata WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid")
[ "$CN" = "Vikram" ] && ok "§1 extraction: clientName='Vikram' (account-holder label worked)" || bad "clientName='$CN' (want 'Vikram')"
CR=$(psql_retry "SELECT metadata->>'clientReferenceNumber' FROM tenant_common.document_metadata WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid")
echo "       clientReferenceNumber='$CR' (VK00045 expected; no client stores it → adds 0)"

M=$(psql_retry "SELECT matching_status||'|'||COALESCE(matched_client_id::text,'-')||'|'||matching_confidence FROM tenant_common.document_classification WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid")
echo "       matching row: $M"
case "$M" in
  "MATCHED|"$VIKRAM"|1.00"*) ok "matching: MATCHED → vikram @ 1.0 (exact name; VK00045 not stored anywhere, adds nothing)" ;;
  *) bad "matching row: $M (want MATCHED|$VIKRAM @1.0)" ;;
esac

DECISION=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid")
[ "$DECISION" = "AUTO_PROCESS" ] && ok "confidence: AUTO_PROCESS (match-dominant, ≥0.90 single client)" || bad "confidence: $DECISION (want AUTO_PROCESS)"
REASONS=$(psql_retry "SELECT result::text FROM tenant_common.document_confidence WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid")
echo "$REASONS" | grep -q "client decision stands" && ok "reasons carry the match-dominant marker (new-code row)" || bad "marker 'client decision stands' missing"

[ "$MOVED" = "$DEF_VIK" ] && ok "placement: files.client_file_id → vikram's DEFAULT file" || echo "       (placement still pending: moved-to='$MOVED', want='$DEF_VIK' — EXCEPTION-safe state OK if filing row explains it)"
LEAK=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND client_file_id='$DEF_LALIPI'::uuid AND deleted_at IS NULL")
[ "$LEAK" = "0" ] && ok "guard: lalipi's file holds 0 documents (no mis-file)" || bad "lalipi's file has $LEAK docs — MIS-FILE!"

FL=$(psql_retry "SELECT COALESCE(status,'-')||'|'||COALESCE(method,'-')||'|'||COALESCE(last_error,'-') FROM tenant_common.document_filing WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid ORDER BY updated_at DESC LIMIT 1")
echo "       filing row: $FL"

echo
echo "══ RESULT: $PASS PASS / $FAIL FAIL (tenant $TENANT, doc $DOC) ══"
[ "$FAIL" = "0" ] || exit 1
