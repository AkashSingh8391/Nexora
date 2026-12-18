#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — QA LIVE PROBE: SHA-256 content-hash dedup
# on interactive upload (QA: "different filename, identical
# content → no new document or version, clear duplicate message").
#
# Isolated probe tenant (register → activate → firm approve).
# Asserts, live against the real PG + Wasabi stack:
#   1. inbox upload of X.pdf            → 200/201, v1
#   2. inbox re-upload of X.pdf         → 409 "Duplicate file detected"
#   3. inbox upload of COPY.pdf (same bytes) → 409 "Duplicate file detected"
#   4. client-file upload Y.pdf         → 201/200, v1
#   5. client-file upload Y-copy.pdf (same bytes) → 409
#   6. files count unchanged, versions count = documents (no bump)
# No shared firm data is touched; probe tenant only.
# ============================================================
set -u
cd "$(dirname "$0")/.."
set -a; source .env 2>/dev/null; set +a

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1

DB_HOST=201.18.201.83; DB_PORT=5432; DB_NAME=haawks; DB_USER=postgres
export PGPASSWORD='p7ptybFHiaW9nzOlytRGHWAMFRaoFFUg2d6wlLJYqQEbPyvkFVbk4wfmEbxGUJ5J'
psql_db() { psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -tAq -c "$1" 2>/dev/null; }
psql_retry() { local out i; for i in 1 2 3 4 5 6 7 8; do out=$(psql_db "$1"); [ -n "$out" ] && break; sleep 3; done; echo "$out"; }

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }

PASS=0; FAIL=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
say()  { echo; echo "══ $1 ══"; }

RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
ADMIN="dedup-$RUN@dedup-probe.test"
APW="DedupProbe#2026"
TENANT=$(node -e 'console.log(require("crypto").randomUUID())')

# ── 0 · isolated firm ─────────────────────────────────────────────────
say "0 · ISOLATED PROBE FIRM"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"Dedup Probe & Co\",\"adminEmail\":\"$ADMIN\",\"adminPassword\":\"$APW\",\"city\":\"DP\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
[ "$(echo "$R" | tail -1)" = "201" ] && ok "register → 201 (tenant $TENANT)" || { bad "register → $(echo "$R"|tail -1)"; exit 1; }

# Dev activation: code lands in Redis otp:email:<sha256(lowercase email)>
activate() {
  local email="$1" tok="$2" h code vrc i
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  for i in $(seq 1 12); do
    curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
    code=$(redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ${REDIS_PASSWORD:+-a "$REDIS_PASSWORD"} GET "otp:email:$h" 2>/dev/null)
    [ -n "$code" ] && break; sleep 5
  done
  [ -n "$code" ] || { echo "no activation code in Redis (otp:email:$h)"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}
TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
activate "$ADMIN" "$TOKP" && ok "activated" || { bad "activation failed"; exit 1; }
TOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOK} -gt 100 ] && ok "staff JWT (${#TOK} chars)" || { bad "login failed after activation"; exit 1; }
B="Authorization: Bearer $TOK"
FID=$(psql_retry "SELECT id FROM tenant_common.firms WHERE tenant_id='$TENANT'::uuid LIMIT 1")
[ -n "$FID" ] && ok "firm row $FID" || { bad "no firm row"; exit 1; }
psql_retry "UPDATE tenant_common.firms SET verification_status='APPROVED' WHERE id='$FID'::uuid AND tenant_id='$TENANT'::uuid" >/dev/null
ok "firm APPROVED"

# ── 1 · two byte-identical PDF fixtures, three filenames ─────────────
say "1 · FIXTURES"
FIX=/tmp/dedup-probe-$RUN; mkdir -p "$FIX"
# x.pdf and x-copy-same-bytes.pdf are byte-identical; y.pdf differs (marker Y).
make_pdf() { printf '%%PDF-1.4\n1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] >> endobj\ntrailer << /Size 4 /Root 1 0 R /M %s >>\n%%%%EOF\n' "$2" > "$1"; }
make_pdf "$FIX/x.pdf" X; cp "$FIX/x.pdf" "$FIX/x-copy-same-bytes.pdf"
make_pdf "$FIX/y.pdf" Y
[ "$(sha256sum "$FIX/x.pdf" | cut -d' ' -f1)" != "$(sha256sum "$FIX/y.pdf" | cut -d' ' -f1)" ] \
  && ok "x.pdf + x-copy-same-bytes.pdf identical; y.pdf DIFFERENT content" \
  || { bad "fixture setup broken: x and y have identical bytes"; exit 1; }
XSHA=$(sha256sum "$FIX/x.pdf" | cut -d' ' -f1)

# ── 2 · INBOX LANE (general tray) ─────────────────────────────────────
say "2 · INBOX LANE: same name, then different name, identical bytes"
R1=$(curl -s -w "\n%{http_code}" -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$FIX/x.pdf")
S1=$(echo "$R1" | tail -1)
[ "$S1" = "200" ] || [ "$S1" = "201" ] && ok "upload x.pdf → $S1 (v1 created)" || bad "upload x.pdf → $S1 | $(echo "$R1"|head -c 200)"

R2=$(curl -s -w "\n%{http_code}" -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$FIX/x.pdf")
S2=$(echo "$R2" | tail -1); M2=$(echo "$R2" | head -1)
[ "$S2" = "409" ] && echo "$M2" | grep -q "Duplicate file detected" && ok "re-upload x.pdf (same name) → 409 'Duplicate file detected'" || bad "same-name re-upload → $S2 | $(echo "$M2"|head -c 200)"

R3=$(curl -s -w "\n%{http_code}" -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$FIX/x-copy-same-bytes.pdf")
S3=$(echo "$R3" | tail -1); M3=$(echo "$R3" | head -1)
[ "$S3" = "409" ] && echo "$M3" | grep -q "Duplicate file detected" && ok "DIFFERENT filename, identical bytes → 409 'Duplicate file detected'" || bad "cross-name upload → $S3 | $(echo "$M3"|head -c 200)"

# ── 3 · CLIENT-FILE LANE ───────────────────────────────────────────────
say "3 · CLIENT-FILE LANE: different filename, identical bytes"
CRES=$(curl -s -w "\n%{http_code}" -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"name\":\"Dedup Probe Ltd\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"dp-$RUN@dedup-probe.test\"],\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
CID=$(echo "$CRES" | head -1 | J '.id')
CF=$(psql_retry "SELECT id FROM tenant_common.client_files WHERE client_id='$CID'::uuid AND tenant_id='$TENANT'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")
[ -n "$CF" ] && ok "client + client file ($CF)" || { bad "no client file"; exit 1; }

R4=$(curl -s -w "\n%{http_code}" -X POST "$CORE/client-files/$CF/upload" -H "$B" -F "file=@$FIX/y.pdf")
S4=$(echo "$R4" | tail -1)
{ [ "$S4" = "200" ] || [ "$S4" = "201" ]; } && ok "upload y.pdf (distinct content) → $S4 — new-document path still works" || bad "upload y.pdf → $S4 | $(echo "$R4"|head -c 200)"

R5=$(curl -s -w "\n%{http_code}" -X POST "$CORE/client-files/$CF/upload" -H "$B" -F "file=@$FIX/x-copy-same-bytes.pdf")
S5=$(echo "$R5" | tail -1); M5=$(echo "$R5" | head -1)
# y.pdf's bytes differ from x's, but the cross-lane content is firm-wide:
# x-copy-same-bytes.pdf was already captured in the firm (inbox x.pdf) → 409.
[ "$S5" = "409" ] && echo "$M5" | grep -q "Duplicate file detected" && ok "cross-lane duplicate (x content into client file) → 409" || bad "cross-lane → $S5 | $(echo "$M5"|head -c 200)"

R6=$(curl -s -w "\n%{http_code}" -X POST "$CORE/client-files/$CF/upload" -H "$B" -F "file=@$FIX/y.pdf" )
S6=$(echo "$R6" | tail -1)
[ "$S6" = "409" ] && ok "re-upload y.pdf (same name, same bytes) → 409" || bad "same-name y re-upload → $S6 | $(echo "$R6"|head -c 160)"

# ── 4 · DB state: no second document, no version bump ────────────────
say "4 · DB STATE (tenant $TENANT)"
NF=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND deleted_at IS NULL")
NV=$(psql_retry "SELECT count(*) FROM tenant_common.file_versions fv JOIN tenant_common.files f ON f.id = fv.file_id WHERE f.tenant_id='$TENANT'::uuid AND f.deleted_at IS NULL")
NS=$(psql_retry "SELECT count(*) FROM tenant_common.files WHERE tenant_id='$TENANT'::uuid AND sha256='$XSHA' AND deleted_at IS NULL")
[ "$NF" = "2" ] && ok "exactly 2 live documents (x + y) — refused uploads created none" || bad "files count = $NF (expected 2)"
[ "$NV" = "2" ] && ok "exactly 2 file_versions rows — no version bump happened" || bad "versions count = $NV (expected 2)"
[ "$NS" = "1" ] && ok "content sha256 $XSHA… appears on exactly 1 document" || bad "sha count = $NS (expected 1)"

# ── 5 · cleanup: soft-leave the probe (no shared data touched) ───────
say "RESULT: $PASS PASS / $FAIL FAIL (probe tenant $TENANT)"
[ "$FAIL" -eq 0 ]
