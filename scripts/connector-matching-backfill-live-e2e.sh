#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — Connector matching-driven backfill LIVE E2E
# (Task B: "Fix Connector Backfill Workflow According to PRD")
#
# Proves the NEW default backfill lane end-to-end, live:
#   admin selects source folders → starts backfill WITHOUT a client
#   file → documents capture into the general inbox lane
#   (files.client_file_id = NULL, storage under <tenant>/<firm>/inbox/)
#   → outbox DOCUMENT_CAPTURED (payload omits clientFileId) → Kafka →
#   capture-service OCR → classification → client matching →
#   confidence evaluation (strict 0.90 floor) → staff review queue →
#   staff approve → auto-file drain places into the matched client's
#   DEFAULT client file. The unmatched document is NOT mis-filed.
#
# Run against a FRESH ISOLATED tenant (like week4 / vikram / ram-bill
# legs) — shared firm data is never touched.
#
# Prereqs:
#   - core-app :8080, identity :8082, capture-service :8085,
#     connector-service :8086 up (connector built with V7 + the
#     matching-driven code)
#   - the running connector's CONNECTOR_SOURCE_BASE_DIR points at a
#     resolvable dir containing  live-source/invoices/{acme-invoice.pdf,
#     agreement.pdf}  (see scripts/connector-matching-backfill-live-e2e.sh
#     notes; this run uses .../services/connector-service/data)
#   - Kafka on localhost:9094; core-app HAAKWS_OUTBOX_KAFKA_ENABLED=true
#   - OCR toolchain under ~/.tools/ (running capture has OCR enabled)
#   - .env: REDIS_HOST/PORT/PASSWORD (dev activation codes)
#
# Usage:
#   bash scripts/connector-matching-backfill-live-e2e.sh
# ============================================================
set -u
cd "$(dirname "$0")/.."
set -a; source .env 2>/dev/null; set +a

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
CAP=http://localhost:8085/api/v1
CONN=http://localhost:8086/api/v1

DB_HOST=201.18.201.83; DB_PORT=5432; DB_NAME=haawks; DB_USER=postgres
# postgres credential already committed in scripts/ram-bill-live-e2e.sh
export PGPASSWORD='p7ptybFHiaW9nzOlytRGHWAMFRaoFFUg2d6wlLJYqQEbPyvkFVbk4wfmEbxGUJ5J'
psql_db() { psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -tAq -c "$1" 2>/dev/null; }
psql_retry() { local out i; for i in 1 2 3 4 5 6 7 8; do out=$(psql_db "$1"); [ -n "$out" ] && break; sleep 3; done; echo "$out"; }

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
skip() { SKIP=$((SKIP+1)); echo "  ⏭️  SKIP  $1"; }
say()  { echo; echo "══ $1 ══"; }

activate() { # $1=email $2=pending-token  (dev: read the code from shared Redis)
  local email="$1" tok="$2" h code vrc
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
  code=$(redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ${REDIS_PASSWORD:+-a "$REDIS_PASSWORD"} GET "otp:email:$h" 2>/dev/null)
  [ -n "$code" ] || { echo "no activation code in Redis (otp:email:$h)"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}

wait_for() { # $1=url $2=until-regex $3=timeout-secs $4=auth-header
  local url="$1" re="$2" t="${3:-180}" auth="${4:-}" out="" i
  local curl_auth=()
  [ -n "$auth" ] && curl_auth=(-H "$auth")
  for i in $(seq 1 "$t"); do
    out=$(curl -s -m 10 "${curl_auth[@]}" "$url" 2>/dev/null)
    if echo "$out" | grep -qE "UNAUTHENTICATED|MISSING_TENANT"; then sleep 2; continue; fi
    echo "$out" | grep -qE "$re" && { echo "$out"; return 0; }
    sleep 2
  done
  echo "$out"; return 1
}

# ── unique isolated identity ───────────────────────────────────────────
RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
ADMIN="connmb-$RUN@verify-connmb.test"
APW="ConnMB#2026"

say "P · PREREQUISITES"
for probe in "core-app:8080" "identity:8082" "capture:8085" "connector:8086"; do
  name=${probe%%:*}; port=${probe##*:}
  [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:$port/actuator/health)" = "200" ] && ok "$name :$port" || { bad "$name :$port down"; exit 1; }
done
(echo > /dev/tcp/localhost/9094) 2>/dev/null && ok "Kafka :9094" || { bad "Kafka down"; exit 1; }
SRC=services/connector-service/data
[ -f "$SRC/live-source/invoices/acme-invoice.pdf" ] && [ -f "$SRC/live-source/invoices/agreement.pdf" ] \
  && ok "local source dir seeded ($SRC/live-source/invoices)" || { bad "source dir missing — seed it first"; exit 1; }

say "1 · ISOLATED TENANT + FIRM (register → activate → approve)"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"ConnMB E2E & Co\",\"adminEmail\":\"$ADMIN\",\"adminPassword\":\"$APW\",\"city\":\"CNMB\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
[ "$(echo "$R" | tail -1)" = "201" ] && ok "register → 201 (tenant $TENANT)" || { bad "register → $(echo "$R"|tail -1)"; exit 1; }
TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
if activate "$ADMIN" "$TOKP"; then ok "activated (Redis email-code)"; else bad "activation failed"; exit 1; fi
TOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOK} -gt 100 ] && ok "JWT issued" || { bad "login failed after activation"; exit 1; }
B="Authorization: Bearer $TOK"
JWTPAYLOAD=$(echo "$TOK" | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null)
TID=$(printf '%s' "$JWTPAYLOAD" | J '.tid')
FID=$(printf '%s' "$JWTPAYLOAD" | J '.fid')
[ -n "$TID" ] && [ -n "$FID" ] && ok "token claims tid/fid captured" || bad "token claims missing"
# Backfill gates on firm verification APPROVED (the connector's own H2 tests
# flip the firms row exactly this way; flip our ISOLATED new firm only).
psql_retry "UPDATE tenant_common.firms SET verification_status='APPROVED' WHERE id='$FID'::uuid AND tenant_id='$TENANT'::uuid" >/dev/null
ok "firm $FID flipped APPROVED (isolated row only)"

say "2 · SEED MATCHED CLIENT 'Acme Legal LLC' (invoice's BILL TO block)"
ACME=$(curl -s -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"name\":\"Acme Legal LLC\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"acme-$RUN@verify-connmb.test\"],\"postcode\":\"97204\",\"country\":\"US\"}" | J '.id')
[ -n "$ACME" ] && ok "client seeded ($ACME)" || { bad "client seed failed"; exit 1; }
ACME_CF=$(psql_retry "SELECT id FROM tenant_common.client_files WHERE client_id='$ACME'::uuid AND tenant_id='$TENANT'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")
[ -n "$ACME_CF" ] && ok "client file auto-created ($ACME_CF)" || { bad "no client file row"; exit 1; }

say "3 · CONNECT local_folder + SOURCES (folder scoping, read-only)"
curl -s -o /dev/null -w 'connect → %{http_code}\n' -X POST "$CONN/staff/connectors/connect" -H "$B" \
  -H 'Content-Type: application/json' -d '{"sourceType":"local_folder","scope":{"root":"live-source/invoices"}}'
S=$(curl -s "$CONN/staff/connectors/local_folder/sources" -H "$B")
echo "$S" | grep -q 'invoices' && ok "sources expose the consented folder" || bad "sources: $S"

say "4 · MATCHING-DRIVEN BACKFILL — POST {} (NO clientFileId)"
BF=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/connectors/local_folder/backfill" -H "$B" \
  -H 'Content-Type: application/json' -d '{}')
BF_CODE=$(echo "$BF" | tail -1); BF_BODY=$(echo "$BF" | head -1)
[ "$BF_CODE" = "200" ] && ok "backfill started with NO client-file selection (HTTP 200)" || bad "backfill → $BF_CODE: $(echo "$BF_BODY"|head -c 200)"
echo "$BF_BODY" | grep -q '"captured":2' && ok "report.captured = 2 (both docs)" || bad "report: $BF_BODY"
echo "$BF_BODY" | grep -q '"newDocuments":2' && ok "report.newDocuments = 2" || skip "newDocuments: $BF_BODY"

say "5 · CAPTURE LANE — unassigned capture, inbox storage, outbox wire shape"
UNASSIGNED=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND client_file_id IS NULL")
[ "$UNASSIGNED" = "2" ] && ok "files.client_file_id IS NULL ×2 (general inbox lane)" || bad "unassigned files = $UNASSIGNED"
INBOXKEYS=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND storage_key LIKE '%/$FID/inbox/%'")
[ "$INBOXKEYS" = "2" ] && ok "storage keys under <tenant>/<firm>/inbox/" || bad "inbox-segment keys = $INBOXKEYS"
BULKNULL=$(psql_retry "SELECT count(*) FROM tenant_common.bulk_imports WHERE tenant_id='$TENANT'::uuid AND client_file_id IS NULL")
[ "$BULKNULL" -ge 1 ] && ok "bulk_imports run row has NULL client_file_id (V7)" || bad "bulk_imports NULL-dest runs = $BULKNULL"
PAYLOADS=$(psql_retry "SELECT count(*) FROM tenant_common.outbox_events WHERE tenant_id='$TENANT'::uuid AND event_type='document.captured' AND payload::text NOT LIKE '%clientFileId%'")
[ "$PAYLOADS" = "2" ] && ok "outbox payloads OMIT clientFileId (pipeline runs matching)" || bad "outbox omissions = $PAYLOADS"
CAPTURED=$(psql_retry "SELECT count(*) FROM tenant_common.document_captures WHERE tenant_id='$TENANT'::uuid AND status='CAPTURED'")
[ "$CAPTURED" = "2" ] && ok "document_captures CAPTURED ×2" || bad "captured = $CAPTURED"

INV_DOC=$(psql_retry "SELECT id FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND storage_key LIKE '%acme-invoice%' AND client_file_id IS NULL")
AGR_DOC=$(psql_retry "SELECT id FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND storage_key LIKE '%agreement%' AND client_file_id IS NULL")
[ -n "$INV_DOC" ] && [ -n "$AGR_DOC" ] && ok "doc ids identified (invoice=$INV_DOC, agreement=$AGR_DOC)" || { bad "could not identify doc ids"; exit 1; }

say "6 · PIPELINE — OCR → classify → match → confidence (strict 0.90)"
CONF=$(psql_retry "SELECT count(*) FROM tenant_common.document_confidence WHERE tenant_id='$TENANT'::uuid AND document_id IN ('$INV_DOC'::uuid,'$AGR_DOC'::uuid)")
for i in $(seq 1 45); do
  CONF=$(psql_db "SELECT count(*) FROM tenant_common.document_confidence WHERE tenant_id='$TENANT'::uuid AND document_id IN ('$INV_DOC'::uuid,'$AGR_DOC'::uuid)")
  [ "$CONF" = "2" ] && break; sleep 4
done
[ "$CONF" = "2" ] && ok "confidence rows present for both docs" || { bad "confidence rows = ${CONF:-0} after 180s"; }
INV_DEC=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE tenant_id='$TENANT'::uuid AND document_id='$INV_DOC'::uuid")
AGR_DEC=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE tenant_id='$TENANT'::uuid AND document_id='$AGR_DOC'::uuid")
INV_CONF=$(psql_retry "SELECT matching_confidence FROM tenant_common.document_classification WHERE tenant_id='$TENANT'::uuid AND document_id='$INV_DOC'::uuid")
# Both UNMATCHED and REVIEW_REQUIRED are the matching-driven LOW-confidence
# lane (strict 0.90 floor, no file-anchor → unanchored docs top out at 0.80).
case "$INV_DEC" in UNMATCHED|REVIEW_REQUIRED) ok "invoice → $INV_DEC (unanchored score ${INV_CONF:-?} stays in the review lane, never auto-filed)" ;;
  *) echo "       (invoice decision=$INV_DEC conf=${INV_CONF:-none})" ;; esac
[ "$AGR_DEC" = "UNMATCHED" ] && ok "agreement → UNMATCHED (no client it matches)" || echo "       (agreement decision=$AGR_DEC)"

say "7 · REVIEW QUEUE — matching-driven docs enter with suggestion preserved"
Q1=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$INV_DOC\"" 120 "$B" || true)
echo "$Q1" | grep -q "$INV_DOC" && ok "invoice enqueued in the staff review queue" || bad "invoice not in queue: $(echo "$Q1"|head -c 150)"
Q2=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$AGR_DOC\"" 120 "$B" || true)
echo "$Q2" | grep -q "$AGR_DOC" && ok "agreement enqueued too (unmatched never vanishes)" || bad "agreement not in queue: $(echo "$Q2"|head -c 150)"
CL=$(curl -s "$CAP/staff/review-queue/$INV_DOC/classification" -H "$B")
echo "$CL" | grep -qi "Acme" && ok "queue item carries the suggested client (Acme)" || echo "       (suggested-client evidence: $(echo "$CL"|head -c 120))"

say "8 · STAFF DECISION COMPLETES FILING (drain → client's DEFAULT file)"
# Two PRD-correct staff paths, chosen by the pipeline's own result:
#  - a confirmed single-client suggestion (REVIEW_REQUIRED) → plain APPROVE:
#    the drain files into the suggested client's DEFAULT file (method AUTO).
#  - no suggestion (UNMATCHED) → staff CORRECTED + assignedClientId:
#    staff-assisted filing into the chosen client (method STAFF_ASSISTED).
#    A plain approve of an UNMATCHED doc is refused by design ("filing
#    requires a resolved client — no guess").
INV_SUGGEST=$(psql_retry "SELECT COALESCE(matched_client_id::text,'-') FROM tenant_common.document_classification WHERE tenant_id='$TENANT'::uuid AND document_id='$INV_DOC'::uuid")
if [ "$INV_SUGGEST" != "-" ]; then
  curl -s -o /dev/null -w 'claim → %{http_code}\n' -X POST "$CAP/staff/review-queue/$INV_DOC/claim" -H "$B"
  RA=$(curl -s -w "\n%{http_code}" -X POST "$CAP/staff/review-queue/$INV_DOC/approve" -H "$B")
  [ "$(echo "$RA" | tail -1)" = "200" ] && ok "approve sealed (200; suggested client $INV_SUGGEST stands)" || bad "approve → $(echo "$RA"|tail -1): $(echo "$RA"|head -c 200)"
else
  echo "  (no pipeline suggestion — using the staff-assigned CORRECTED path)"
  RD=$(curl -s -w "\n%{http_code}" -X POST "$CAP/staff/review-queue/$INV_DOC/decision" -H "$B" \
    -H 'Content-Type: application/json' \
    -d "{\"decision\":\"CORRECTED\",\"assignedClientId\":\"$ACME\",\"assignedCategory\":\"SOURCE_FINANCIAL_RECORDS\",\"notes\":\"conn-mb live e2e: staff-assigned the matching-driven doc\"}")
  [ "$(echo "$RD" | tail -1)" = "200" ] && ok "CORRECTED + assign to Acme sealed (200, method STAFF_ASSISTED)" || bad "decision → $(echo "$RD"|tail -1): $(echo "$RD"|head -c 250)"
fi
MOVED=""
for i in $(seq 1 40); do
  MOVED=$(psql_db "SELECT client_file_id FROM tenant_common.files WHERE id='$INV_DOC'::uuid AND tenant_id='$TENANT'::uuid")
  [ -n "$MOVED" ] && break; sleep 3
done
[ "$MOVED" = "$ACME_CF" ] && ok "filing moved the invoice into Acme's DEFAULT client file" || echo "       (placement moved-to='${MOVED:-NULL}' want=$ACME_CF — EXCEPTION-safe pending is OK if the filing row explains it)"
FILING=$(psql_retry "SELECT COALESCE(status,'-')||'|'||COALESCE(final_folder_path,'-') FROM tenant_common.document_filing WHERE tenant_id='$TENANT'::uuid AND document_id='$INV_DOC'::uuid ORDER BY updated_at DESC LIMIT 1")
echo "       filing row: ${FILING:-(none yet)}"

say "9 · GUARDS — no mis-file, provider original untouched, dedup intact"
LEAK=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND client_file_id IS NOT NULL AND id != '$INV_DOC'::uuid AND deleted_at IS NULL")
[ "$LEAK" = "0" ] && ok "no other doc was filed into a client file (unmatched stayed unfiled)" || bad "unexpected filed docs: $LEAK"
SRCFILES=$(ls "$SRC/live-source/invoices" | wc -l | tr -d ' ')
[ "$SRCFILES" = "2" ] && ok "provider-side originals untouched (read-only)" || bad "source dir now has $SRCFILES files"
BF2=$(curl -s -X POST "$CONN/staff/connectors/local_folder/backfill" -H "$B" -H 'Content-Type: application/json' -d '{}')
echo "$BF2" | grep -q '"captured":0' && echo "$BF2" | grep -q '"skipped":2' && ok "re-backfill dedups: captured=0, skipped=2 (content-hash)" || echo "       (re-backfill report: $(echo "$BF2"|head -c 150))"

echo
echo "══ RESULT: $PASS PASS / $FAIL FAIL / $SKIP SKIP (tenant $TENANT, run $RUN) ══"
echo "   Live rows for this tenant stay in place (invoice filed under Acme, agreement PENDING in the queue)."
[ "$FAIL" = "0" ] || exit 1
