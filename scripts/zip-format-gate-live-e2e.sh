#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — Automatic ZIP Extraction & Per-Document OCR
# LIVE E2E: the bulk channel's format gate (2026-12-15 capability)
#
# Proves the NEW per-item format behavior end-to-end on real
# infra (remote PG + Kafka :9094 + Wasabi + live OCR pipeline):
#   a ZIP with MIXED members POSTed to /staff/bulk-imports (V7
#   matching lane, no clientFileId)
#   → the walk's signature-first format gate routes each item:
#       supported (pdf / image / docx / xlsx)  → captured through
#         the capture pipeline (OCR → classify → match → queue)
#       unsupported (txt / exe / a bare .zip container) →
#         terminal-SKIPPED with an UNSUPPORTED_FORMAT reason,
#         NEVER stored and NEVER sent to the OCR extractor —
#         siblings proceed (the "OCR failed" inbox rows for
#         directly-uploaded archives are prevented here)
#   → the §8 reconciliation report derives the new fields
#     unsupported / ocrCompleted / classificationCompleted from
#     persisted state (not claims)
#   → a re-import of the same archive de-duplicates the captured
#     member by content hash; the unsupported members keep
#     skipping
#   → encrypted archives and entry-count bombs are refused (400)
#     and create NO run
#
# One FRESH ISOLATED tenant — no shared firm data is touched.
# Regression on the original ZIP lane (safety rejections, filing,
# dedup, cross-tenant) is covered by zip-bulk-import-live-e2e.sh.
#
# Prereqs: core-app :8080, identity :8082, capture :8085,
#   connector :8086 (rebuilt with the format-gate code) up; Kafka
#   :9094; OCR toolchain under ~/.tools/; .env REDIS_*; remote PG
#   reachable as postgres (dev).
#
# Usage:
#   bash scripts/zip-format-gate-live-e2e.sh
# ============================================================
set -u
cd "$(dirname "$0")/.."
set -a; source .env 2>/dev/null; set +a

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
CAP=http://localhost:8085/api/v1
CONN=http://localhost:8086/api/v1

DB_HOST=201.18.201.83; DB_PORT=5432; DB_NAME=haawks; DB_USER=postgres
# credential already committed in the other live-e2e scripts (dev)
export PGPASSWORD='p7ptybFHiaW9nzOlytRGHWAMFRaoFFUg2d6wlLJYqQEbPyvkFVbk4wfmEbxGUJ5J'
psql_db() { psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -tAq -c "$1" 2>/dev/null; }
psql_retry() { local out i; for i in 1 2 3 4 5 6 7 8; do out=$(psql_db "$1"); [ -n "$out" ] && break; sleep 3; done; echo "$out"; }

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }
JN() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{const v=JSON.parse(s)$1;process.stdout.write(v==null?'':String(v))})"; }

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
say()  { echo; echo "══ $1 ══"; }

activate() { # $1=email $2=pending-token
  local email="$1" tok="$2" h code vrc
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
  code=$(redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ${REDIS_PASSWORD:+-a "$REDIS_PASSWORD"} GET "otp:email:$h" 2>/dev/null)
  [ -n "$code" ] || { echo "no activation code in Redis (otp:email:$h)"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}

new_tenant() { # $1=email $2=firmName — emit "EMAIL|TOK|TID|TID|FID"
  local email="$1" name="$2" R TOKP TOK JW TID FID TN
  TN=$(node -e 'console.log(require("crypto").randomUUID())')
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

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
ADMINA="zipgate-$RUN@a-zipgate.test"
SRC=services/connector-service/data

say "P · PREREQUISITES"
for probe in "core-app:8080" "identity:8082" "capture:8085" "connector:8086"; do
  name=${probe%%:*}; port=${probe##*:}
  [ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:$port/actuator/health)" = "200" ] && ok "$name :$port" || { bad "$name :$port down"; exit 1; }
done
(echo > /dev/tcp/localhost/9094) 2>/dev/null && ok "Kafka :9094" || { bad "Kafka down"; exit 1; }
[ -f "$SRC/live-source/invoices/acme-invoice.pdf" ] && ok "live fixture ($SRC/live-source/invoices)" || { bad "fixture missing"; exit 1; }

say "1 · FRESH ISOLATED TENANT + SEED CLIENT"
A=$(new_tenant "$ADMINA" "ZipGate & Co"); [ -n "$A" ] && ok "tenant registered+activated+approved" || { bad "tenant setup failed: $A"; exit 1; }
IFS='|' read -r _ A_TOK A_TENANT _ A_FID <<< "$A"
BA="Authorization: Bearer $A_TOK"
ACME=$(curl -s -X POST "$CORE/clients" -H "$BA" -H 'Content-Type: application/json' \
  -d "{\"name\":\"Acme Legal LLC\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"acme-$RUN@zipgate.test\"],\"postcode\":\"97204\",\"country\":\"US\"}" | J '.id')
[ -n "$ACME" ] && ok "client 'Acme Legal LLC' seeded ($ACME)" || { bad "client seed failed"; exit 1; }

say "2 · BUILD THE ARCHIVES (mixed / encrypted / entry-bomb)"
WORK=$(mktemp -d /tmp/zipgate-$RUN.XXXX)
# mixed: 4 items — 1 supported (real PDF), 3 unsupported (txt / exe / a
# bare .zip container whose inner file is itself unsupported)
mkdir -p "$WORK/mixed/docs" "$WORK/inner"
cp "$SRC/live-source/invoices/acme-invoice.pdf" "$WORK/mixed/docs/acme-invoice.pdf"
printf 'Plain-text notes, not a document.\n' > "$WORK/mixed/docs/readme.txt"
head -c 64 /dev/urandom > "$WORK/mixed/tool.exe"
printf 'X' > "$WORK/inner/inner.txt"
( cd "$WORK/inner" && zip -q out.zip inner.txt ) && cp "$WORK/inner/out.zip" "$WORK/mixed/archive.zip"
( cd "$WORK/mixed" && zip -qr "$WORK/mixed.zip" . )
# encrypted: PKZIP-encrypted member (zip -e) — the pre-scan must refuse
cp "$SRC/live-source/invoices/agreement.pdf" "$WORK/enc-src.pdf"
( cd "$WORK" && zip -q -e -P 'zipgate' encrypted.zip enc-src.pdf )
# entry-count bomb: 10001 tiny members > the 10000-file cap
python3 - "$WORK/bomb-many.zip" <<'PYEOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as z:
    for i in range(10001):
        z.writestr("f%05d.pdf" % i, b"%PDF-1.4 fake\n")
PYEOF
unzip -l "$WORK/mixed.zip" 2>/dev/null | grep -cE '\.(pdf|txt|exe|zip)$' >/dev/null \
  && ok "archives built (mixed ×4 items / encrypted / 10001-entry bomb)" || { bad "fixture build failed"; exit 1; }

say "3 · FORMAT GATE — MIXED ARCHIVE (V7 lane, no clientFileId)"
R1=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" \
  -F "file=@$WORK/mixed.zip;type=application/zip" -F "sourceName=zipgate-mixed-$RUN")
[ "$(echo "$R1" | tail -1)" = "200" ] && ok "mixed import accepted (HTTP 200)" || bad "import → $(echo "$R1"|tail -1): $(echo "$R1"|head -1|head -c 200)"
RUNA=$(echo "$R1" | head -1 | J '.importId')
[ -n "$RUNA" ] && ok "run $RUNA" || { bad "no import id"; exit 1; }
[ "$(echo "$R1"|head -1|JN '.report.captured')" = "1" ] && ok "report.captured = 1 (only the PDF is a document)" || bad "captured = $(echo "$R1"|head -1|JN '.report.captured') report: $(echo "$R1"|head -1|head -c 250)"
[ "$(echo "$R1"|head -1|JN '.report.skipped')" = "3" ] && ok "report.skipped = 3 (txt + exe + bare zip)" || bad "skipped = $(echo "$R1"|head -1|JN '.report.skipped')"
[ "$(echo "$R1"|head -1|JN '.report.unsupported')" = "3" ] && ok "report.unsupported = 3 (new §8 field, state-derived)" || bad "unsupported = $(echo "$R1"|head -1|JN '.report.unsupported')"
echo "$R1" | head -1 | grep -q '"UNSUPPORTED_FORMAT' && ok "skippedItems carry the UNSUPPORTED_FORMAT reasons" || bad "no reason strings: $(echo "$R1"|head -1|head -c 300)"
echo "$R1" | head -1 | grep -q '"item":"archive.zip"' && ok "the bare .zip container itself is a SKIPPED item (never unpacked recursively, never OCR'd)" || bad "archive.zip not in skippedItems"

# DB ground truth: the 3 unsupported members left NO document behind
ST=$(psql_retry "SELECT status, count(*) FROM tenant_common.bulk_import_items WHERE tenant_id='$A_TENANT'::uuid AND import_id='$RUNA'::uuid GROUP BY status ORDER BY status")
echo "$ST" | grep -q "CAPTURED|1" && echo "$ST" | grep -q "SKIPPED|3" && ok "items: CAPTURED ×1 + SKIPPED ×3 (durable queue rows)" || bad "item statuses: $ST"
KEYS=$(psql_retry "SELECT item_key FROM tenant_common.bulk_import_items WHERE tenant_id='$A_TENANT'::uuid AND import_id='$RUNA'::uuid AND last_error LIKE 'UNSUPPORTED_FORMAT%' ORDER BY item_key")
echo "$KEYS" | grep -q "archive.zip" && echo "$KEYS" | grep -q "docs/readme.txt" && echo "$KEYS" | grep -q "tool.exe" \
  && ok "skip reasons persisted on exactly the 3 unsupported items" || bad "skipped keys: $KEYS"
[ "$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid")" = "1" ] \
  && ok "unsupported members created NO files rows (only the PDF is a document)" || bad "files rows = $(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid")"
[ "$(psql_retry "SELECT count(*) FROM tenant_common.outbox_events WHERE tenant_id='$A_TENANT'::uuid AND event_type='document.captured'")" = "1" ] \
  && ok "one outbox document.captured event (the PDF only — no OCR push for the 3)" || bad "outbox = $(psql_retry "SELECT count(*) FROM tenant_common.outbox_events WHERE tenant_id='$A_TENANT'::uuid AND event_type='document.captured'")"
INVD=$(psql_retry "SELECT id FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid AND storage_key LIKE '%acme-invoice%'")
[ -n "$INVD" ] && ok "PDF document $INVD in the pipeline" || { bad "no PDF document row"; exit 1; }

# §8 NEW fields, state-derived: poll until the OCR leg + queue catch up.
# (classificationCompleted stays 0 in the matching lane — matching-driven
# docs are UNCLASSIFIED by design; the field still reports its real value.)
OCR_DONE=""
for i in $(seq 1 100); do
  REP=$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA")
  OCR_DONE=$(echo "$REP" | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{const j=JSON.parse(s);process.stdout.write((j.ocrCompleted>=1&&j.pendingReview>=1)?'1':'0')}catch(e){process.stdout.write('0')}})")
  [ "$OCR_DONE" = "1" ] && break; sleep 4
done
[ "$OCR_DONE" = "1" ] && ok "report.ocrCompleted ≥ 1 + pendingReview ≥ 1 (state-derived; the §8 downstream fields are live)" || bad "downstream fields not settled after 400s: $(echo "$REP"|head -c 250)"
echo "       §8 field values at rest: ocrCompleted=$(echo "$REP"|JN '.ocrCompleted') classificationCompleted=$(echo "$REP"|JN '.classificationCompleted') unsupported=$(echo "$REP"|JN '.unsupported')"
DEC=$(psql_retry "SELECT decision FROM tenant_common.document_confidence WHERE tenant_id='$A_TENANT'::uuid AND document_id='$INVD'::uuid")
case "$DEC" in UNMATCHED|REVIEW_REQUIRED) ok "PDF → decision $DEC (below the 0.90 auto-file floor: never auto-filed)" ;;
  *) bad "unexpected decision '$DEC' — the gate or auto-file logic changed" ;; esac
Q=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$INVD\"" 150 "$BA" || true)
echo "$Q" | grep -q "$INVD" && ok "PDF reached the staff review queue (the pipeline leg is intact)" || bad "PDF not in the queue: $(echo "$Q"|head -c 150)"
[ "$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA" | JN '.filed')" = "0" ] && ok "report.filed = 0 (nothing auto-filed — the lane never pre-approves)" || bad "filed != 0"

say "4 · RE-IMPORT THE SAME ARCHIVE — de-dup + unsupported persist"
R2=$(curl -s -X POST "$CONN/staff/bulk-imports" -H "$BA" -F "file=@$WORK/mixed.zip;type=application/zip" -F "sourceName=zipgate-again-$RUN")
RUNB=$(echo "$R2" | J '.importId')
[ "$(echo "$R2"|JN '.report.captured')" = "0" ] && ok "re-import captured 0 (content-hash de-dup of the PDF)" || bad "re-import captured = $(echo "$R2"|JN '.report.captured')"
[ "$(echo "$R2"|JN '.report.skipped')" = "4" ] && ok "re-import skipped 4 (1 CONTENT_ALREADY_CAPTURED + 3 UNSUPPORTED)" || bad "skipped = $(echo "$R2"|JN '.report.skipped')"
echo "$R2" | grep -q '"CONTENT_ALREADY_CAPTURED"' && ok "the PDF's skip reason is CONTENT_ALREADY_CAPTURED" || bad "no de-dup reason: $(echo "$R2"|head -c 250)"
[ "$(echo "$R2"|JN '.report.unsupported')" = "3" ] && ok "report.unsupported still 3 on the re-import run" || bad "re-import unsupported = $(echo "$R2"|JN '.report.unsupported')"
[ "$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$A_TENANT'::uuid")" = "1" ] && ok "still exactly 1 file row (nothing stored twice)" || bad "files rows grew"

say "5 · SAFETY — encrypted + entry-count-bomb are refused, no run"
C1=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" -F "file=@$WORK/encrypted.zip;type=application/zip")
[ "$(echo "$C1"|tail -1)" = "400" ] && echo "$C1" | head -1 | grep -qi "encrypted\|Invalid ZIP" \
  && ok "encrypted archive → 400 (the pre-scan refuses it up front, no run): $(echo "$C1"|head -1|head -c 120)" || bad "encrypted → $(echo "$C1"|tail -1): $(echo "$C1"|head -1|head -c 200)"
C2=$(curl -s -w "\n%{http_code}" -X POST "$CONN/staff/bulk-imports" -H "$BA" -F "file=@$WORK/bomb-many.zip;type=application/zip")
[ "$(echo "$C2"|tail -1)" = "400" ] && ok "10001-entry bomb → 400 (entry-count cap): $(echo "$C2"|head -1|head -c 120)" || bad "bomb → $(echo "$C2"|tail -1): $(echo "$C2"|head -1|head -c 200)"
echo "$C2" | head -1 | grep -q "10000-file" && ok "bomb rejection names the 10000-file cap" || bad "no cap message: $(echo "$C2"|head -1|head -c 200)"
RUNS=$(psql_retry "SELECT count(*) FROM tenant_common.bulk_imports WHERE tenant_id='$A_TENANT'::uuid")
[ "$RUNS" = "2" ] && ok "rejections created NO run rows (still 2 runs)" || bad "runs = $RUNS (expected 2)"

say "6 · QUEUE + DOWNSSTREAM STATE (final)"
PR=$(curl -s "$CONN/staff/bulk-imports/$RUNA" -H "$BA" | JN '.pendingReview')
[ "$PR" = "1" ] && ok "run A pendingReview = 1 (the PDF, open in the queue)" || bad "pendingReview = ${PR:-0}"
echo
echo "══ RESULT: $PASS PASS / $FAIL FAIL (tenant $A_TENANT, runs $RUNA/$RUNB) ══"
echo "   Live rows stay: 1 PENDING review-queue doc (the PDF) in the isolated tenant."
rm -rf "$WORK"
[ "$FAIL" = "0" ] || exit 1
