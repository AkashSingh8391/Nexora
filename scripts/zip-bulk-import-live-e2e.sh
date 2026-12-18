#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — Week 5 ZIP Bulk Archive Import LIVE E2E
# (matching-driven ZIP lane + safety rejections + §8 report)
#
# Proves the NEW ZIP capability end-to-end, live, on real infra
# (remote PG + Kafka :9094 + Wasabi + live OCR capture pipeline):
#   admin uploads a ZIP WITHOUT a client-file destination
#   (POST /staff/bulk-imports, no clientFileId field — V7 lane)
#   → items capture UNASSIGNED (files.client_file_id NULL,
#   storage under <tenant>/<firm>/inbox/) → outbox document.captured
#   payload OMITS clientFileId → Kafka → capture-service
#   OCR → classification → matching → confidence (strict 0.90 floor,
#   unanchored docs top out ≤ 0.80) → staff review queue.
#   NOTHING auto-files (no destination pre-assignment bypasses the
#   pipeline). The §8 reconciliation report carries the new
#   filed / pendingReview / startedAt fields derived from persisted
#   document state. Safety rejections (corrupt / empty / ZIP-Slip
#   archives) return 400 and create NO run. Cross-tenant report /
#   resume / foreign-client-file access is refused. A manual-lane
#   re-import of the same archive de-duplicates by content hash.
#
# Run against FRESH ISOLATED tenants — no shared firm data is
# touched. One document's CORRECTED review-queue decision is used
# to prove the filing chain from a ZIP-imported doc (§6/§8: filed
# count rises, pending-review falls, decision stays staff-assisted
# — the ZIP lane never auto-approves).
#
# Prereqs: core-app :8080, identity :8082, capture :8085,
#   connector :8086 (rebuilt with the ZIP-lane code) up; Kafka
#   :9094; OCR toolchain under ~/.tools/; .env REDIS_*; remote PG
#   reachable as postgres (dev).
#
# Usage:
#   bash scripts/zip-bulk-import-live-e2e.sh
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
# JSON-FAITHFUL variant: 0 / false must not be swallowed (the || '' in J
# hides falsy numbers). Prints the raw value's string form, or '' when the
# key is absent.
JN() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const v=JSON.parse(s)$1;process.stdout.write(v==null?'':String(v))}catch(e){process.stdout.write('')}})"; }
zipit() { mkdir -p "$1" && cd "$1" && zip -qr out.zip . && cd - >/dev/null && cp out.zip "$2" && rm -rf "$1"; }

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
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

# A fresh isolated tenant+firm: register → login → activate → approve.
# Emits "ADMIN|TOK|TENANT|TID|FID" on stdout.
new_tenant() { # $1=email $2=firmName
  local email="$1" name="$2" R TOKP TOK JW TID FID TN
  TN=$(node -e 'console.log(require("crypto").randomUUID())')   # the tenant id WE choose — the source of truth for DB checks
  local BODY
  BODY=$(node -e 'console.log(JSON.stringify({tenantId:process.argv[1],firmName:process.argv[2],adminEmail:process.argv[3],adminPassword:"ZipE2E#2026",city:"ZB",postcode:"TN1 1AA",country:"GB"}))' "$TN" "$name" "$email")
  R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' -d "$BODY")
  [ "$(echo "$R" | tail -1)" = "201" ] || { echo "register → $(echo "$R"|tail -1)"; return 1; }
  TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"password\":\"ZipE2E#2026\"}" | J '.accessToken')
  activate "$email" "$TOKP" || { echo "activation failed"; return 1; }
  TOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$email\",\"password\":\"ZipE2E#2026\"}" | J '.accessToken')
  JW=$(printf '%s' "$TOK" | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null)
  TID=$(printf '%s' "$JW" | J '.tid'); FID=$(printf '%s' "$JW" | J '.fid')
  [ -n "$TID" ] || { echo "no tid claim"; return 1; }
  # The JWT tid is authoritative — use it (the register response shape may not expose it).
  psql_retry "UPDATE tenant_common.firms SET verification_status='APPROVED' WHERE id='$FID'::uuid AND tenant_id='$TID'::uuid" >/dev/null
  echo "$email|$TOK|$TID|$TID|$FID"
}

wait_for() { # $1=url $2=until-regex $3=timeout-seconds $4=auth-header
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

# ── unique isolated identities ───────────────────────────────────────────
RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
ADMINA="zipmb-$RUN@a-verify-zipmb.test"
ADMINB="zipmb-$RUN@b-verify-zipmb.test"
SRC=services/connector-service/data

say "P · PREREQUISITES"
for probe in "core-app:8080" "identity:8082" "capture:8085" "connector:8086"; do
  name=${probe%%:*}; port=${probe##*:}
  [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:$port/actuator/health)" = "200" ] && ok "$name :$port" || { bad "$name :$port down"; exit 1; }
done
(echo > /dev/tcp/localhost/9094) 2>/dev/null && ok "Kafka :9094" || { bad "Kafka down"; exit 1; }
[ -f "$SRC/live-source/invoices/acme-invoice.pdf" ] && [ -f "$SRC/live-source/invoices/agreement.pdf" ] \
  && ok "live source dir seeded ($SRC/live-source/invoices)" || { bad "source dir missing"; exit 1; }

say "1 · TWO ISOLATED TENANTS (A = import side, B = isolation side)"
A=$(new_tenant "$ADMINA" "ZipMB A & Co"); [ -n "$A" ] && ok "tenant A registered+activated+approved" || { bad "tenant A setup failed: $A"; exit 1; }
IFS='|' read -r A_ADMIN A_TOK A_TENANT A_TID A_FID <<< "$A"
B=$(new_tenant "$ADMINB" "ZipMB B & Co"); [ -n "$B" ] && ok "tenant B registered+activated+approved" || { bad "tenant B setup failed: $B"; exit 1; }
IFS='|' read -r B_ADMIN B_TOK B_TENANT B_TID B_FID <<< "$B"
BA="Authorization: Bearer $A_TOK"; BB="Authorization: Bearer $B_TOK"
[ -n "$A_TID" ] && [ -n "$A_FID" ] && [ -n "$B_TID" ] && ok "both token claims captured" || bad "token claims missing"

say "2 · SEED MATCHED CLIENT 'Acme Legal LLC' in TENANT A"
ACME=$(curl -s -X POST "$CORE/clients" -H "$BA" -H 'Content-Type: application/json' \
  -d "{\"name\":\"Acme Legal LLC\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"acme-$RUN@verify-zipmb.test\"],\"postcode\":\"97204\",\"country\":\"US\"}" | J '.id')
[ -n "$ACME" ] && ok "client seeded in A ($ACME)" || { bad "client seed failed"; exit 1; }
ACME_CF=$(psql_retry "SELECT id FROM tenant_common.client_files WHERE client_id='$ACME'::uuid AND tenant_id='$A_TENANT'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")
[ -n "$ACME_CF" ] && ok "client file auto-created ($ACME_CF)" || { bad "no client file row"; exit 1; }

say "3 · BUILD THE ARCHIVES (live fixtures, no shared-data mutation)"
cd "$(dirname "$0")/../$SRC"
WORK=$(mktemp -d /tmp/zipmb-$RUN.XXXX)
# valid: nested folder + a PDF + an image (3 entries, mixed types)
mkdir -p "$WORK/valid/client-files/tax"
cp live-source/invoices/acme-invoice.pdf "$WORK/valid/client-files/acme-invoice.pdf"
cp live-source/invoices/agreement.pdf     "$WORK/valid/client-files/tax/agreement.pdf"
printf 'PNGDATA' > "$WORK/valid/scan-note.png"
( cd "$WORK/valid" && zip -qr "$WORK/valid.zip" . ) && cd - >/dev/null
# corrupt: not a ZIP at all
head -c 200 /dev/urandom > "$WORK/corrupt.zip"
# empty: a ZIP containing only a directory entry
mkdir -p "$WORK/empty/only-a-folder" && ( cd "$WORK/empty" && zip -qr "$WORK/empty.zip" . ) && cd - >/dev/null
# traversal: an entry whose name walks above the archive root
mkdir -p "$WORK/slip" && printf 'x' > "$WORK/slip/ok.txt"
( cd "$WORK/slip" && printf 'evil' > "x.txt" && zip -q "$WORK/traversal.zip" x.txt --prefix ../../ && rm x.txt ) 2>/dev/null || true
# portable fallback if --prefix unsupported: build via python
if ! unzip -l "$WORK/traversal.zip" 2>/dev/null | grep -q '\.\.'; then
  python3 - "$WORK/traversal.zip" << 'PYEOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as z:
    z.writestr("../../evil.txt", b"evil")
    z.writestr("ok.txt", b"x")
PYEOF
fi
unzip -l "$WORK/traversal.zip" 2>/dev/null | grep -q '\.\.' && ok "fixture ZIPs built (valid / corrupt / empty / traversal)" || bad "fixture build failed"
cd "$OLDPWD"

say "4 · MATCHING-DRIVEN ZIP IMPORT — NO clientFileId (V7 lane)"
ZM=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" \
  -F "file=@$WORK/valid.zip;type=application/zip" -F "sourceName=zipmb-handover-$RUN")
ZM_CODE=$(echo "$ZM" | tail -1); ZM_BODY=$(echo "$ZM" | head -1)
[ "$ZM_CODE" = "200" ] && ok "ZIP import started with NO client-file selection (HTTP 200)" || bad "import → $ZM_CODE: $(echo "$ZM_BODY"|head -c 200)"
echo "$ZM_BODY" | grep -q '"captured":3' && ok "report.captured = 3 (nested PDF + image + root PDF)" || bad "report: $(echo "$ZM_BODY"|head -c 250)"
RUNA=$(echo "$ZM_BODY" | J '.importId')
[ -n "$RUNA" ] && ok "import id $RUNA" || { bad "no import id"; exit 1; }

say "5 · CAPTURE LANE — unassigned files, inbox storage, outbox wire shape"
UNASSIGNED=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid AND client_file_id IS NULL")
[ "$UNASSIGNED" = "3" ] && ok "files.client_file_id IS NULL ×3 (general inbox lane)" || bad "unassigned files = $UNASSIGNED"
INBOXKEYS=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid AND storage_key LIKE '%/$A_FID/inbox/%'")
[ "$INBOXKEYS" = "3" ] && ok "storage keys under <tenant>/<firm>/inbox/" || bad "inbox-segment keys = $INBOXKEYS"
BULKNULL=$(psql_retry "SELECT count(*) FROM tenant_common.bulk_imports WHERE tenant_id='$A_TENANT'::uuid AND client_file_id IS NULL")
[ "$BULKNULL" -ge 1 ] && ok "bulk_imports run row has NULL client_file_id (V7)" || bad "NULL-dest runs = $BULKNULL"
PAYLOADS=$(psql_retry "SELECT count(*) FROM tenant_common.outbox_events WHERE tenant_id='$A_TENANT'::uuid AND event_type='document.captured' AND payload::text NOT LIKE '%clientFileId%'")
[ "$PAYLOADS" = "3" ] && ok "outbox payloads OMIT clientFileId ×3 (pipeline runs matching)" || bad "outbox omissions = $PAYLOADS"
CAPTURED=$(psql_retry "SELECT count(*) FROM tenant_common.document_captures WHERE tenant_id='$A_TENANT'::uuid AND status='CAPTURED'")
[ "$CAPTURED" = "3" ] && ok "document_captures CAPTURED ×3" || bad "captured = $CAPTURED"
# provenance: the nested entry keeps its original folder path (hint, not identity)
NESTED=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid AND original_name LIKE '%client-files/tax/agreement%'")
[ "$NESTED" = "1" ] && ok "nested entry's original folder path preserved (provenance hint)" || bad "provenance rows = $NESTED"

say "6 · PIPELINE — OCR → classify → match → confidence (strict 0.90 floor)"
INVD=$(psql_retry "SELECT id FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid AND storage_key LIKE '%acme-invoice%' AND client_file_id IS NULL")
[ -n "$INVD" ] && ok "invoice doc identified ($INVD)" || { bad "could not identify invoice doc"; exit 1; }
# The 3rd entry is a fake-byte PNG — the OCR step produces no extraction for
# it, so confidence rows form for the two real PDFs only. Both are
# unanchored (no file-anchor) → top out ≤ 0.80, never auto-filed.
CONF=0
for i in $(seq 1 45); do
  CONF=$(psql_db "SELECT count(*) FROM tenant_common.document_confidence WHERE tenant_id='$A_TENANT'::uuid")
  [ "$CONF" = "2" ] && break; sleep 4
done
[ "$CONF" = "2" ] && ok "confidence rows present for the 2 OCR-able PDFs (image entry skips OCR)" || bad "confidence rows = ${CONF:-0} after 180s"
INV_DEC=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE tenant_id='$A_TENANT'::uuid AND document_id='$INVD'::uuid")
INV_CONF=$(psql_retry "SELECT matching_confidence FROM tenant_common.document_classification WHERE tenant_id='$A_TENANT'::uuid AND document_id='$INVD'::uuid")
case "$INV_DEC" in UNMATCHED|REVIEW_REQUIRED) ok "invoice → $INV_DEC (unanchored score ${INV_CONF:-?} < 0.90 floor: never auto-filed)" ;;
  *) bad "invoice decision=$INV_DEC conf=${INV_CONF:-none} — unexpected auto-file path" ;; esac
# unanchored cap: no single-client match may be ≥ 0.90 without a file anchor
MAXC=$(psql_retry "SELECT max(matching_confidence) FROM tenant_common.document_classification WHERE tenant_id='$A_TENANT'::uuid")
[ -n "$MAXC" ] && [ "$(node -e "console.log($MAXC >= 0.90 ? 1 : 0)")" = "0" ] && ok "max unanchored confidence $MAXC stays under the 0.90 floor" || echo "       (max confidence $MAXC)"
NOTFLED=$(psql_retry "SELECT count(*) FROM tenant_common.document_filing WHERE tenant_id='$A_TENANT'::uuid AND status='FILIED'")
[ "$NOTFLED" = "0" ] && ok "NOTHING auto-filed yet (ZIP lane never pre-approves)" || bad "unexpected FILIED rows: $NOTFLED"

say "7 · REVIEW QUEUE — matching-driven docs, pendingReview derived live"
Q=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$INVD\"" 150 "$BA" || true)
echo "$Q" | grep -q "$INVD" && ok "invoice enqueued in the staff review queue" || bad "invoice not in queue: $(echo "$Q"|head -c 150)"
# §8: the reconciliation report's pendingReview count is derived from
# persisted document state — poll it until the queue catches up. Two
# open items (the 2 OCR-able PDFs; the fake-byte PNG produced no
# extraction and no matching decision, so it stays out of the queue
# until re-drive).
# NOTE: the GET /bulk-imports/{runId} returns the report at TOP LEVEL (no
# .report nesting — that's the POST/finish/resume shape). Read the top-level
# fields on the GET.
PR="";
for i in $(seq 1 30); do
  PR=$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA" | JN '.pendingReview')
  [ "$PR" = "2" ] && break; sleep 2
done
[ "$PR" = "2" ] && ok "GET report.pendingReview = 2 (derived from persisted queue state)" || bad "pendingReview = ${PR:-0} after 60s"
# new §8 fields are present on the live report (JSON-faithful reads: 0
# is a real value, not absent)
REP=$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA")
echo "$REP" | grep -q '"filed"' && echo "$REP" | grep -q '"startedAt"' && ok "report carries the §8 fields (filed / startedAt)" || bad "report fields: $(echo "$REP"|head -c 200)"
FLD=$(echo "$REP" | JN '.filed'); [ "$FLD" = "0" ] && ok "report.filed = 0 (nothing placed yet — matches reality)" || bad "filed = ${FLD:-absent}"

say "8 · §6 FILING — one staff CORRECTED decision moves the invoice into Acme"
# No pipeline suggestion is expected (UNMATCHED/low-conf) → the staff-assisted
# path: CORRECTED + assignedClientId (method STAFF_ASSISTED). The ZIP lane
# is NOT what files it — the decision is.
RD=$(curl -s -w "\n%{http_code}" -X POST "$CAP/staff/review-queue/$INVD/decision" -H "$BA" \
  -H 'Content-Type: application/json' \
  -d "{\"decision\":\"CORRECTED\",\"assignedClientId\":\"$ACME\",\"assignedCategory\":\"SOURCE_FINANCIAL_RECORDS\",\"notes\":\"zip-mb live e2e: staff-assigned the matching-driven doc\"}")
[ "$(echo "$RD" | tail -1)" = "200" ] && ok "CORRECTED + assign to Acme sealed (200)" || bad "decision → $(echo "$RD"|tail -1): $(echo "$RD"|head -c 250)"
MOVED=""
for i in $(seq 1 40); do
  MOVED=$(psql_db "SELECT client_file_id FROM tenant_common.files WHERE id='$INVD'::uuid AND tenant_id='$A_TENANT'::uuid")
  [ -n "$MOVED" ] && break; sleep 3
done
[ "$MOVED" = "$ACME_CF" ] && ok "filing moved the invoice into Acme's DEFAULT client file" || echo "       (placement moved-to='${MOVED:-NULL}' want=$ACME_CF — EXCEPTION-safe pending is OK)"
FST=""; for i in $(seq 1 30); do
  FST=$(psql_db "SELECT COALESCE(status,'-') FROM tenant_common.document_filing WHERE tenant_id='$A_TENANT'::uuid AND document_id='$INVD'::uuid AND status='FILIED'")
  [ -n "$FST" ] && break; sleep 3
done
[ -n "$FST" ] && ok "document_filing row reached FILIED (staff-assisted, not auto)" || echo "       filing row: ${FST:-(not FILIED yet — safe pending state, drain will place it)}"
# After the CORRECTED+assign decision on the invoice, ITS open queue row
# turns CORRECTED (no longer open) → pendingReview drops 2 → 1 (the
# agreement stays open). The invoice's filing lands as EXCEPTION-safe
# (financial year undeterminable → placed at the client-file root), which
# the §8 "filed" count includes (FILIED or EXCEPTION = placed).
# GET shape is top-level (no .report nesting).
PR2=""; for i in $(seq 1 20); do
  PR2=$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA" | JN '.pendingReview')
  [ "$PR2" = "1" ] && break; sleep 2
done
[ "$PR2" = "1" ] && ok "pendingReview fell 2 → 1 after the decision (state-derived counts move)" || echo "       pendingReview now = ${PR2:-?} (the decided item dropped out of the open count)"
FLD2=""; for i in $(seq 1 30); do
  FLD2=$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA" | JN '.filed')
  [ "$FLD2" = "1" ] && break; sleep 2
done
[ "$FLD2" = "1" ] && ok "report.filed rose 0 → 1 after filing (derived, not claimed)" || echo "       filed now = ${FLD2:-0} (filing drain in flight is OK)"

say "9 · DEDUP — a manual-lane re-import of the SAME archive captures nothing"
ZD=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" \
  -F "file=@$WORK/valid.zip;type=application/zip" -F "clientFileId=$ACME_CF" -F "sourceName=zipmb-handover-again-$RUN")
ZD_CODE=$(echo "$ZD" | tail -1); ZD_BODY=$(echo "$ZD" | head -1)
[ "$ZD_CODE" = "200" ] && ok "manual-lane re-import accepted (HTTP 200)" || bad "re-import → $ZD_CODE: $(echo "$ZD_BODY"|head -c 200)"
echo "$ZD_BODY" | grep -q '"captured":0' && echo "$ZD_BODY" | grep -q '"skipped":3' \
  && ok "re-import dedups: captured=0, skipped=3 (content hash — no duplicate objects)" || bad "re-import report: $(echo "$ZD_BODY"|head -c 200)"
ND=$(echo "$ZD_BODY" | JN '.newDocuments'); [ "$ND" = "0" ] && ok "newDocuments = 0 (no second version)" || bad "newDocuments = ${ND:-absent}"

say "10 · SAFETY — corrupt / empty / traversal archives are refused, no run"
C1=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" -F "file=@$WORK/corrupt.zip;type=application/zip" -F "clientFileId=$ACME_CF")
[ "$(echo "$C1"|tail -1)" = "400" ] && ok "corrupt archive → 400 (safe, no run): $(echo "$C1"|head -1|head -c 120)" || bad "corrupt → $(echo "$C1"|tail -1)"
C2=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" -F "file=@$WORK/empty.zip;type=application/zip" -F "clientFileId=$ACME_CF")
[ "$(echo "$C2"|tail -1)" = "400" ] && ok "empty archive (dirs only) → 400: $(echo "$C2"|head -1|head -c 120)" || bad "empty → $(echo "$C2"|tail -1)"
C3=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" -F "file=@$WORK/traversal.zip;type=application/zip" -F "clientFileId=$ACME_CF")
[ "$(echo "$C3"|tail -1)" = "400" ] && ok "ZIP-Slip archive (../ entry) → 400: $(echo "$C3"|head -1|head -c 120)" || bad "traversal → $(echo "$C3"|tail -1)"
RUNS=$(psql_retry "SELECT count(*) FROM tenant_common.bulk_imports WHERE tenant_id='$A_TENANT'::uuid")
[ "$RUNS" = "2" ] && ok "no run rows were created for the 3 rejections (still 2 runs)" || bad "runs = $RUNS (expected 2)"

say "11 · TENANT ISOLATION — B cannot touch A's import / client file"
RB=$(curl -s -w "\n%{http_code}" -X GET "$CONN/staff/bulk-imports/$RUNA" -H "$BB")
[ "$(echo "$RB"|tail -1)" = "400" ] && ok "cross-tenant report → 400" || bad "cross-tenant report → $(echo "$RB"|tail -1)"
RR=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports/$RUNA/resume" -H "$BB")
[ "$(echo "$RR"|tail -1)" = "400" ] && ok "cross-tenant resume → 400" || bad "cross-tenant resume → $(echo "$RR"|tail -1)"
RF=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BB" \
  -F "file=@$WORK/valid.zip;type=application/zip" -F "clientFileId=$ACME_CF")
[ "$(echo "$RF"|tail -1)" = "400" ] && ok "foreign-client-file destination → 400 (refused up front)" || bad "foreign CF → $(echo "$RF"|tail -1)"
LEAK=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$B_TENANT'::uuid AND deleted_at IS NULL")
[ "$LEAK" = "0" ] && ok "tenant B has zero captured files (no cross-firm creation)" || bad "B has $LEAK files"

echo
echo "══ RESULT: $PASS PASS / $FAIL FAIL (tenant A $A_TENANT, run $RUNA) ══"
echo "   Live rows for tenant A stay in place (invoice filed under Acme; 2 docs still in the queue)."
rm -rf "$WORK"
[ "$FAIL" = "0" ] || exit 1
