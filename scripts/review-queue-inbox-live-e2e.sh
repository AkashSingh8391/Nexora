#!/usr/bin/env bash
# ============================================================================
# Live E2E: General Inbox REVIEW_REQUIRED items must appear in the Staff
# Review Queue for grant-scoped (non-wildcard) reviewers — the fileScope fix
# regression, verified with a REAL uploaded document in an ISOLATED tenant.
#
# Flow:
#   1. Provision an isolated probe tenant/firm (register → Redis OTP activate).
#   2. Invite a STAFF member (role without `*`, ZERO client-file grants) and
#      activate them.
#   3. Upload a low-confidence document to the General Inbox → the pipeline
#      (OCR → classification → matching → confidence) enqueues a PENDING
#      document_review_queue row (decision REVIEW_REQUIRED/UNMATCHED).
#   4. Assert:
#        - admin (`*` bypass) sees the item in GET /staff/review-queue
#        - STAFF (empty grant set → inbox-only branch) ALSO sees it   ← the fix
#        - STAFF can open the item's detail panel
#        - the document is STILL in the General Inbox tray (unchanged)
#        - a client-file document the STAFF has NO grant on stays HIDDEN
#          (no widening of client-file scoping)
#
# Isolated tenant → no existing production data is touched; the probe tenant
# and its rows are new. No commit / no push.
#
#   bash scripts/review-queue-inbox-live-e2e.sh
#   requires :8080 (core-app) :8082 (identity) :8085 (capture-service + Kafka)
#   + Redis (OTP activation) + remote PG (row assertions).
# ============================================================================
set -uo pipefail
ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
CAP=http://localhost:8085/api/v1

DB_HOST=201.18.201.83; DB_USER=postgres; DB_NAME=haawks
export PGPASSWORD='p7ptybFHiaW9nzOlytRGHWAMFRaoFFUg2d6wlLJYqQEbPyvkFVbk4wfmEbxGUJ5J'
REDIS_PASSWORD='2W8uJgVBuPI3vs8sI2AKHaZePy6PSzJWq27kF07jj4in15776Ecpwqdvs1qF9fay'

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }
psql_db() { psql -h "$DB_HOST" -U "$DB_USER" -d "$DB_NAME" -tAq -c "$1" 2>/dev/null; }
psql_retry() { local out i; for i in 1 2 3 4 5; do out=$(psql_db "$1"); [ -n "$out" ] && break; sleep 2; done; echo "$out"; }

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }

activate() { # $1=email $2=pending-token
  local email="$1" tok="$2" h code vrc
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
  code=$(redis-cli -h 201.18.201.83 -p 6379 -a "$REDIS_PASSWORD" GET "otp:email:$h" 2>/dev/null | tr -d '\r')
  [ -n "$code" ] || { echo "no activation code in Redis"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}

# ── 0 · prerequisites ────────────────────────────────────────────────────
for p in 8080 8082 8085; do
  [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:$p/actuator/health)" = "200" ] || { echo "port :$p down"; exit 1; }
done
(echo > /dev/tcp/localhost/9094) 2>/dev/null || { echo "Kafka down"; exit 1; }
PY=/home/akash/.tools/ocr-venv/bin/python
[ -x "$PY" ] || PY=python3

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
ADMIN="rinq-$RUN@review-inbox.test"
APW="Rinq#Admin$RUN"
STAFF_MAIL="rinq-$RUN-staff@review-inbox.test"
SPW="Rinq#Staff$RUN"

echo "══ 1 · ISOLATED TENANT $TENANT (run $RUN) ══"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H "Content-Type: application/json" \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"Rinq & Co\",\"adminEmail\":\"$ADMIN\",\"adminPassword\":\"$APW\",\"city\":\"RINQ\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
[ "$(echo "$R" | tail -1)" = "201" ] && ok "register → 201" || { bad "register → $(echo "$R"|tail -1)"; exit 1; }
P=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
activate "$ADMIN" "$P" || { bad "admin activation failed"; exit 1; }
TOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOK} -gt 100 ] && ok "admin activated + JWT" || { bad "admin login"; exit 1; }
B="Authorization: Bearer $TOK"

echo "══ 2 · STAFF member (STAFF role, ZERO client-file grants) ══"
ROLES=$(curl -s "$CORE/team/roles" -H "$B")
STAFF_ROLE=$(echo "$ROLES" | J ".find(r=>r.name==='STAFF').id")
[ -n "$STAFF_ROLE" ] || STAFF_ROLE=$(echo "$ROLES" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const a=JSON.parse(s);process.stdout.write((a.find(r=>r.name==='STAFF')||{}).id||'')}catch(e){process.stdout.write('')}})")
[ -n "$STAFF_ROLE" ] && ok "STAFF role located (no \`*\")" || { bad "no STAFF role in catalog"; exit 1; }
M=$(curl -s -X POST "$CORE/team/members" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$STAFF_MAIL\",\"roleId\":\"$STAFF_ROLE\"}")
SU=$(echo "$M" | J '.id')
[ -n "$SU" ] && ok "staff invited ($SU)" || { bad "staff invite: $M"; exit 1; }
curl -s -o /dev/null -X POST "$CORE/team/members/$SU/approve" -H "$B"
curl -s -o /dev/null -X POST "$CORE/team/members/$SU/password" -H "$B" -H 'Content-Type: application/json' -d "{\"password\":\"$SPW\"}"
# Team invite+approve produces a directly-ACTIVE member (PENDING_APPROVAL →
# ACTIVE on approve) — NOT the register-path email-activation, so no
# /auth/email-code + Redis readback step is needed here.
STOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$STAFF_MAIL\",\"password\":\"$SPW\"}" | J '.accessToken')
[ ${#STOK} -gt 100 ] && ok "staff ACTIVE (grant-scoped)" || { bad "staff login"; exit 1; }
SB="Authorization: Bearer $STOK"

# ── probe document: the week-4 low-confidence statement (REVIEW_REQUIRED
#    by the pipeline's OWN gates — no thresholds are touched) ──
PROBE=/tmp/rinq-$RUN.pdf
node -e "
const path='$PROBE';
require('fs').writeFileSync(path, Buffer.from('','utf8'));
" 2>/dev/null || true
"$PY" - "$PROBE" "$STAFF_MAIL" <<'PYEOF'
import sys
try:
    import fitz
except Exception:
    import pymupdf as fitz
out, staff_mail = sys.argv[1], sys.argv[2]
doc = fitz.open()
page = doc.new_page()
y = 64
for line in [
    "BANK STATEMENT",
    "",
    "Account Holder: Rinq Probe Ltd",
    "Account Number: 9990 0011 2233",
    "Period ending 31 July 2026.",
    "",
    "This document mentions no firm client by name.",
]:
    page.insert_text((56, y), line, fontsize=11, fontname="helv")
    y += 16
doc.save(out, garbage=4, deflate=True)
print(f"  wrote {out}")
PYEOF
[ -s "$PROBE" ] && ok "probe PDF generated (low-confidence by design)" || { bad "probe PDF generation"; exit 1; }

echo "══ 3 · INBOX UPLOAD → pipeline → PENDING queue row ══"
UP=$(curl -s -w "\n%{http_code}" -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$PROBE;filename=rinq-statement.pdf")
DOC=$(echo "$UP" | head -1 | J '.documentId')
[ -n "$DOC" ] && ok "inbox upload → 201 ($DOC)" || { bad "upload: $(echo "$UP"|tail -1)"; exit 1; }

C=""
for i in $(seq 1 60); do
  C=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid LIMIT 1")
  [ -n "$C" ] && break; sleep 2
done
[ -n "$C" ] && ok "confidence decision: $C" || { bad "no confidence row after 120s"; exit 1; }
Q=$(psql_retry "SELECT status FROM tenant_common.document_review_queue WHERE document_id='$DOC'::uuid AND tenant_id='$TENANT'::uuid LIMIT 1")
[ "$Q" = "PENDING" ] && ok "PENDING queue row exists (creation side intact)" || { bad "queue row: '$Q' (decision $C)"; exit 1; }
CFN=$(psql_retry "SELECT count(*) FROM tenant_common.client_file_grants WHERE user_id='$SU'::uuid AND tenant_id='$TENANT'::uuid")
[ "$CFN" = "0" ] && ok "staff holds ZERO client-file grants (grant-scoped path)" || bad "staff grants: $CFN"

echo "══ 4 · VISIBILITY through GET /staff/review-queue ══"
ADMIN_Q=$(curl -s "$CAP/staff/review-queue?size=50" -H "$B")
echo "$ADMIN_Q" | grep -q "\"documentId\":\"$DOC\"" && ok "admin (\`*\`) sees the inbox item" || bad "admin does NOT see the item (baseline broken?)"
STAFF_Q=$(curl -s "$CAP/staff/review-queue?size=50" -H "$SB")
echo "$STAFF_Q" | grep -q "\"documentId\":\"$DOC\"" \
  && ok "grant-scoped STAFF sees the General Inbox item   ← THE FIX" \
  || bad "STAFF still blind to the inbox item — bug not fixed"
DETAIL=$(curl -s -w "\n%{http_code}" "$CAP/staff/review-queue/$DOC" -H "$SB")
[ "$(echo "$DETAIL" | tail -1)" = "200" ] && ok "STAFF can open the item's detail panel" || bad "STAFF detail → $(echo "$DETAIL"|tail -1)"

echo "══ 5 · document REMAINS in the General Inbox tray ══"
INBOX=$(curl -s "$CORE/inbox/documents" -H "$B")
echo "$INBOX" | grep -q "$DOC" && ok "item still listed in /inbox/documents (not removed on review)" \
  || bad "inbox listing lost the document"

echo "══ 6 · client-file documents are NOT widened for the STAFF ══"
# Seed a client-file document + queue row owned by the probe tenant (new data,
# isolated tenant) that the STAFF has no grant on — it must stay hidden.
# `files` needs filename + original_name (NOT NULL) + a firm_id; there is no
# upload_source column on that table (upload lane lives in capture events).
CLIENT=$(curl -s -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"name\":\"rinq-hidden-$RUN\",\"clientType\":\"SOLE_TRADER\",\"emails\":[\"$STAFF_MAIL\"]}" | J '.id')
CFID=$(psql_retry "SELECT id FROM tenant_common.client_files WHERE client_id='$CLIENT'::uuid AND tenant_id='$TENANT'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL LIMIT 1")
FIRM=$(psql_retry "SELECT firm_id::text FROM tenant_common.document_review_queue WHERE tenant_id='$TENANT'::uuid LIMIT 1")
DOC2=$(psql_retry "INSERT INTO tenant_common.files (id,tenant_id,firm_id,client_file_id,folder_id,storage_key,original_name,filename,uploaded_at) SELECT gen_random_uuid(), '$TENANT'::uuid, '$FIRM'::uuid, '$CFID'::uuid, NULL, 'probe/hidden.pdf', 'hidden-clientfile.pdf', 'hidden-clientfile.pdf', now() RETURNING id")
psql_retry "INSERT INTO tenant_common.document_review_queue (id,tenant_id,firm_id,document_id,original_filename,document_type,category,metadata,review_reason,status,enqueued_at,updated_at)
SELECT gen_random_uuid(), '$TENANT'::uuid, '$FIRM'::uuid, '$DOC2', 'hidden-clientfile.pdf','BANK_STATEMENT','SOURCE_FINANCIAL_RECORDS','{}','NO_CLIENT_MATCH','PENDING',now(),now()" >/dev/null
[ -n "$DOC2" ] && ok "ungranted client-file queue row seeded" || bad "client-file seed failed"
STAFF_Q2=$(curl -s "$CAP/staff/review-queue?size=50" -H "$SB")
echo "$STAFF_Q2" | grep -q "\"documentId\":\"$DOC2\"" \
  && bad "ungranted client-file document LEAKED to STAFF (scope widened!)" \
  || ok "ungranted client-file doc stays hidden (grants unchanged)"
ADMIN_Q2=$(curl -s "$CAP/staff/review-queue?size=50" -H "$B")
echo "$ADMIN_Q2" | grep -q "\"documentId\":\"$DOC2\"" \
  && ok "admin still sees both items (wildcard path intact)" \
  || bad "admin lost the client-file item"

echo
echo "════ RESULT: $PASS passed, $FAIL failed ════"
echo "  probe tenant $TENANT · doc $DOC (decision $C, queue $Q)"
[ "$FAIL" = "0" ] && echo "  ✔ inbox REVIEW_REQUIRED items reach grant-scoped staff; inbox tray unchanged; no scope widening"
exit "$FAIL"
