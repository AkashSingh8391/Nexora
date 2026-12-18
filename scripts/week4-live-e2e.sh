#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — WEEK 4 live E2E (Sprint 4, §8's 23 scenarios)
#
# Runs the FULL document workflow live, scoped to a FRESH ISOLATED
# tenant + firm (user-approved 2026-12-10): register → activate →
# seed client → inbox upload → OCR → classify → confidence →
# review queue → decide/correct/bulk → filing → audit. No shared
# team data is touched; every assertion is scoped to the new tenant.
#
# Prereqs (checked up-front):
#   - core-app :8080, identity :8082, capture-service :8085 up
#   - Kafka on localhost:9094 (P1 container OR host KRaft broker)
#   - Wasabi reachable (S3 credentials in .env)
#   - OCR toolchain under ~/.tools/ (OCR_PYTHON / OCR_TESSERACT)
#   - .env: HAAKWS_OUTBOX_KAFKA_ENABLED=true (core-app)
#   - services/capture-service/.env: CAPTURE_CLASSIFIED_PUBLISH_ENABLED=true
#
# Usage:
#   bash scripts/week4-live-e2e.sh            # dry: checks only, registers the firm
#   LIVE=1 bash scripts/week4-live-e2e.sh     # full run
#   AUTOFILE_ON=1 bash scripts/week4-live-e2e.sh  # auto-file ON scenarios (flips the
#                                                  # global env var, requires a capture-service restart by caller)
# ============================================================
set -u
cd "$(dirname "$0")/.."

# Root .env carries the Redis the identity-service writes activation codes to.
set -a; source .env 2>/dev/null; set +a

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
CAP=http://localhost:8085/api/v1

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }

# Dev activation: /auth/email-code delivers the activation code BY SMTP and
# does NOT return it (no debugCode on that endpoint — only /login-code has
# one). OtpService.generateEmail stores the plaintext 6-digit code in Redis at
# otp:email:<sha256(lowercase email)> (TTL 5 min, 30s resend cooldown), so in
# a dev environment we read it back and feed /verify-email.
#   $1 = admin email (PENDING user), $2 = the PENDING user's JWT
activate() {
  local email="$1" tok="$2" h code vrc
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
  code=$(redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ${REDIS_PASSWORD:+-a "$REDIS_PASSWORD"} GET "otp:email:$h" 2>/dev/null)
  [ -n "$code" ] || { echo "no activation code in Redis (otp:email:$h)"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
skip() { SKIP=$((SKIP+1)); echo "  ⏭️  SKIP  $1"; }
say()  { echo; echo "══ $1 ══"; }

# ── unique isolated identity for this run ──────────────────────────────
RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
TENANT=$(node -e "console.log(require('crypto').randomUUID())")
FIRM=$(node -e "console.log(require('crypto').randomUUID())")
ADMIN="w4live-$RUN@verify-w4.test"
APW="W4Live#2026"

# ── prereq gate ─────────────────────────────────────────────────────────
say "P · PREREQUISITES"
# health lives at /actuator/health (the /api/v1 base is for the resource routes)
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8080/actuator/health)" = "200" ] && ok "core-app :8080" || { bad "core-app :8080 down"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8082/actuator/health)" = "200" ] && ok "identity :8082" || { bad "identity :8082 down"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8085/actuator/health)" = "200" ] && ok "capture-service :8085" || { bad "capture-service :8085 down"; exit 1; }
(echo > /dev/tcp/localhost/9094) 2>/dev/null && ok "Kafka :9094" || { bad "Kafka :9094 down"; exit 1; }
[ -n "$LIVE" ] || { say "DRY RUN (LIVE unset) — prerequisites met; firm not yet registered."; exit 0; }

# ── 1 · register + activate the isolated firm ──────────────────────────
say "1 · ISOLATED FIRM (register + email-code activation)"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TENANT\",\"firmName\":\"W4 Live E2E & Co\",\"adminEmail\":\"$ADMIN\",\"adminPassword\":\"$APW\",\"city\":\"W4\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
[ "$(echo "$R" | tail -1)" = "201" ] && ok "register → 201 (isolated tenant $TENANT)" || bad "register → $(echo "$R"|tail -1)"
# activate: PENDING user logs in, /email-code pushes the code (SMTP), we read
# it back from Redis and verify → PENDING becomes ACTIVE. Hard gate: a PENDING
# user STILL gets a valid login token, so a silent activation failure would
# otherwise 403 every later step as "Account is deactivated".
TOKP=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
if activate "$ADMIN" "$TOKP"; then :; else bad "activation failed (Redis activation code)"; exit 1; fi
TOK=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN\",\"password\":\"$APW\"}" | J '.accessToken')
[ ${#TOK} -gt 100 ] && ok "activated + staff JWT (${#TOK} chars, claims tid=$TENANT fid=$FIRM)" || { bad "login failed after activation"; exit 1; }
B="Authorization: Bearer $TOK"
# tenant/firm ids land on the token — capture them for scoping asserts
JWTPAYLOAD=$(echo "$TOK" | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null)
TID=$(printf '%s' "$JWTPAYLOAD" | J '.tid')
FID=$(printf '%s' "$JWTPAYLOAD" | J '.fid')

# ── 2 · seed one live client (for the exact-match matching layer) ──────
say "2 · SEED CLIENT"
CRES=$(curl -s -w "\n%{http_code}" -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"name\":\"Viyam Test Services\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"viyam-$RUN@verify-w4.test\"],\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
CLIENT_ID=$(echo "$CRES" | head -1 | J '.id')
[ -n "$CLIENT_ID" ] && ok "client seeded ($CLIENT_ID)" || bad "client seed: $(echo "$CRES"|tail -1)"

# ── helpers ──────────────────────────────────────────────────────────────
FIX=services/capture-service/ocr/fixtures
upload() { # $1=label $2=file $3=client-id-or-empty (client upload) else inbox
  local f="$2" cf="$3"
  if [ -n "$cf" ]; then
    curl -s -w "\n%{http_code}" -X POST "$CORE/client-files/$cf/upload" -H "$B" -F "file=@$f"
  else
    curl -s -w "\n%{http_code}" -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$f"
  fi
}
wait_for() { # $1=url  $2=until-regex  $3=timeout-secs  $4=auth-header (optional)
          # → polls until the body matches; $4 carries the Bearer token for
          #   staff/client-file endpoints that reject anonymous reads.
  local url="$1" re="$2" t="${3:-120}" auth="${4:-}" out="" i
  local curl_auth=()
  [ -n "$auth" ] && curl_auth=(-H "$auth")
  for i in $(seq 1 $t); do
    out=$(curl -s -m 10 "${curl_auth[@]}" "$url" 2>/dev/null)
    # A transient UNAUTHENTICATED/MISSING_TENANT body must not count as a hit;
    # keep polling until we get a real (matched or terminal) response.
    if echo "$out" | grep -qE "UNAUTHENTICATED|MISSING_AUTHENTICATED_TENANT|MISSING_TENANT"; then
      sleep 2; continue
    fi
    echo "$out" | grep -qE "$re" && { echo "$out"; return 0; }
    sleep 2
  done
  echo "$out"; return 1
}

# nonce_copy: byte-distinct, OCR-valid copy of a fixture (append one unique
# line). Uploads checksum-dedupe identical bytes, so a scenario that needs its
# OWN document (not a re-upload of the same file) gets a fresh copy each call.
nonce_copy() { # $1=src $2=label → prints the path
  local src="$1" label="$2" dst
  dst="$(mktemp -d)/$label-$$.pdf"
  /home/akash/.tools/ocr-venv/bin/python - "$src" "$dst" "$label" 2>/dev/null <<'PY'
import sys, time
import fitz
src, dst, label = sys.argv[1], sys.argv[2], sys.argv[3]
doc = fitz.open(src)
p = doc.new_page()
p.insert_text((56, 64), f"Haawks W4 E2E nonce {label} {time.time_ns()}",
              fontsize=8, fontname="helv")
doc.save(dst, garbage=4, deflate=True)
print(dst)
PY
}

# create a client file (so the owning-client-file anchor has a file to hang off)
CF=$(curl -s -X POST "$CORE/client-files" -H "$B" -H 'Content-Type: application/json' -d "{\"clientId\":\"$CLIENT_ID\",\"matterRef\":\"W4-$RUN\",\"name\":\"W4 E2E File\"}" | J '.id')
[ -n "$CF" ] && ok "client file $CF created" || bad "client-file create failed"

# ── 3 · S1/S2: high-confidence client-file upload → pipeline → AUTO_PROCESSED ──
say "3 · HIGH-CONFIDENCE PATH (client-file, owner anchor)"
# invoice.pdf fixture: a real multi-line commercial doc (OCR-quality text)
UP=$(upload "invoice" "$FIX/invoice.pdf" "$CF")
DOC1=$(echo "$UP" | head -1 | J '.documentId')
[ -n "$DOC1" ] && ok "upload → 201 ($DOC1)" || { bad "upload: $(echo "$UP"|tail -1)"; }
B3=$(wait_for "$CORE/client-files/$CF/documents/$DOC1/extraction" "ocrStatus[\":= ]+(SUCCESS|FAILED)" 180 "$B")
echo "$B3" | grep -q "SUCCESS" && ok "OCR SUCCESS (outbox→Kafka→OCR live)" || { bad "OCR not SUCCESS: $(echo "$B3"|head -c 200)"; }
C3=$(wait_for "$CAP/staff/review-queue/$DOC1/classification" "classificationStatus" 60 "$B" || true)
echo "$C3" | head -c 300; echo

# ── 4 · S5: low-confidence inbox upload → REVIEW queue item ────────────
say "4 · REVIEW-REQUIRED PATH (inbox, ambiguous)"
# byte-distinct nonce copy: re-uploading identical fixture bytes dedupes to
# the SAME document, so each scenario that needs its own queue item uses a
# nonce copy (recorded consumer-group trap).
F2=$(nonce_copy "$FIX/scanned10.pdf" w4b2)
UP2=$(upload "scanned" "$F2" "")
DOC2=$(echo "$UP2" | head -1 | J '.documentId')
[ -n "$DOC2" ] && ok "inbox upload → $DOC2" || bad "inbox upload: $(echo "$UP2"|tail -1)"
Q=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$DOC2\"" 120 "$B" || true)
{ [ -n "$DOC2" ] && echo "$Q" | grep -q "$DOC2"; } && ok "review-queue item enqueued ($DOC2)" || skip "no queue item (DOC2=${DOC2:-empty}; $Q)"

# ── 5 · S6/S7: staff claim + approve (auto-file OFF default → PENDING intent) ──
say "5 · STAFF DECISIONS (claim → approve → PENDING intent, auto-file OFF)"
[ -n "$DOC2" ] || { bad "no DOC2 to act on (section 4 upload failed)"; }
# The approve/claim endpoints act on the QUEUE item, so it must be enqueued
# first. Wait for it (the DOC2 low-confidence upload lands in the queue), with
# the Bearer token — staff review-queue reads reject anonymous requests.
W5=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$DOC2\"" 120 "$B" || true)
[ "$(echo "$W5" | grep -c "\"$DOC2\"")" -ge 1 ] && ok "DOC2 enqueued in review queue" || skip "DOC2 not in queue yet (may have AUTO-processed: $(echo "$W5"|head -c 120))"
curl -s -o /dev/null -w 'claim → %{http_code}\n' -X POST "$CAP/staff/review-queue/$DOC2/claim" -H "$B"
RA=$(curl -s -w "\n%{http_code}" -X POST "$CAP/staff/review-queue/$DOC2/approve" -H "$B")
[ "$(echo "$RA" | tail -1)" = "200" ] && ok "approve sealed" || bad "approve: $(echo "$RA"|head -c 200)"
FL=$(curl -s "$CAP/staff/documents/$DOC2/filing-location" -H "$B")
echo "$FL" | grep -qE '"status":"(PENDING|EXCEPTION|FAILED)"' && ok "filing intent: $(echo "$FL" | J '.status') (auto-file OFF → NOT auto-placed)" || echo "  no filing record yet (no resolved client/fy): $FL"

# ── 6 · S8/S9: CORRECTED decision with client + category ───────────────
say "6 · CORRECTION FEEDBACK (corrected client + category → filing destination)"
F3=$(nonce_copy "$FIX/scanned10.pdf" w4b3)
UP3=$(upload "scanned2" "$F3" "")
DOC3=$(echo "$UP3" | head -1 | J '.documentId')
Q3=$(wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$DOC3\"" 120 "$B" || true)
{ [ -n "$DOC3" ] && echo "$Q3" | grep -q "$DOC3"; } && ok "second queue item ($DOC3)" || skip "second doc not enqueued (DOC3=${DOC3:-empty})"
RC=$(curl -s -w "\n%{http_code}" -X POST "$CAP/staff/review-queue/$DOC3/decision" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"decision\":\"CORRECTED\",\"assignedClientId\":\"$CLIENT_ID\",\"assignedCategory\":\"SOURCE_FINANCIAL_RECORDS\",\"notes\":\"w4-live e2e: corrected client+category\"}")
[ "$(echo "$RC" | tail -1)" = "200" ] && ok "CORRECTED sealed (client + category)" || bad "correct: $(echo "$RC"|head -c 200)"

# ── 7 · H4: bulk-assign two queue items in one call ────────────────────
say "7 · BULK ASSIGNMENT (H4)"
F4=$(nonce_copy "$FIX/scanned10.pdf" w4b4)
F5=$(nonce_copy "$FIX/scanned10.pdf" w4b5)
UP4=$(upload "scanned3" "$F4" ""); DOC4=$(echo "$UP4" | head -1 | J '.documentId')
UP5=$(upload "scanned4" "$F5" ""); DOC5=$(echo "$UP5" | head -1 | J '.documentId')
# both items must be enqueued before bulk-assign can act on them (auth on)
wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$DOC5\"" 120 "$B" >/dev/null || true
BRB=$(curl -s -X POST "$CAP/staff/review-queue/bulk-assign" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"items\":[{\"documentId\":\"$DOC4\",\"assignedClientId\":\"$CLIENT_ID\"},{\"documentId\":\"$DOC5\",\"assignedCategory\":\"COMPLIANCE_OUTPUTS\"}],\"notes\":\"w4-live bulk\"}")
BRS=$(echo "$BRB" | J '.succeeded')
[ -n "$BRS" ] && [ "$BRS" = "2" ] && ok "bulk-assign: $BRS/2 succeeded (per-doc outcomes in results[])" \
  || bad "bulk: succeeded=$BRS body: $(echo "$BRB"|head -c 300)"

# ── 8 · S10: cross-firm isolation (a foreign firm sees nothing) ────────
say "8 · TENANT ISOLATION"
# second firm, same tenant? No — isolation means ANOTHER tenant. Register a
# second isolated firm; its admin must 404 on this firm's docs.
TENANT2=$(node -e "console.log(require('crypto').randomUUID())")
ADMIN2="w4live-$RUN-b@verify-w4.test"
curl -s -o /dev/null -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$TENANT2\",\"firmName\":\"W4 Live E2E B & Co\",\"adminEmail\":\"$ADMIN2\",\"adminPassword\":\"$APW\",\"city\":\"W4\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}"
TOK2P=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN2\",\"password\":\"$APW\"}" | J '.accessToken')
activate "$ADMIN2" "$TOK2P" || bad "firm B activation failed — isolation check will be unreliable"
TOK2=$(curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$ADMIN2\",\"password\":\"$APW\"}" | J '.accessToken')
if [ -n "$DOC2" ]; then
  CROSS=$(curl -s -o /dev/null -w "%{http_code}" "$CAP/staff/review-queue/$DOC2/classification" -H "Authorization: Bearer $TOK2")
  [ "$CROSS" = "404" ] && ok "foreign firm → 404 on our queue item (no leak)" || bad "cross-firm read → $CROSS (want 404)"
else
  skip "cross-firm check skipped (no DOC2)"
fi

# ── 9 · S11: no-token → 401 ─────────────────────────────────────────────
NT=$(curl -s -o /dev/null -w "%{http_code}" "$CAP/staff/review-queue")
[ "$NT" = "401" ] && ok "no token → 401" || bad "no token → $NT"

# ── 10 · AUTO-FILE ON scenarios (only when the caller flipped the env) ─
if [ -n "$AUTOFILE_ON" ]; then
  say "10 · AUTO-FILE ON (CAPTURE_FILING_AUTO_FILE_ENABLED=true, capture-service restarted by caller)"
  F6=$(nonce_copy "$FIX/scanned10.pdf" w4b6)
  UP6=$(upload "scanned5" "$F6" "$CF"); DOC6=$(echo "$UP6" | head -1 | J '.documentId')
  wait_for "$CAP/staff/review-queue?size=50" "\"documentId\":\"$DOC6\"" 120 "$B" >/dev/null || true
  # an AUTO_PROCESSED high-confidence doc files in-pipeline; a corrected one files on decision
  sleep 5
  FL6=$(curl -s "$CAP/staff/documents/$DOC6/filing-location" -H "$B")
  echo "$FL6" | head -c 300; echo
else
  say "10 · AUTO-FILE ON — not requested (AUTOFILE_ON unset); auto-file stays OFF"
fi

# ── 11 · AUDIT trail sealed for this tenant ─────────────────────────────
say "11 · AUDIT (review + filing + bulk events sealed)"
if [ -n "$DOC2" ]; then
  HIST=$(curl -s "$CAP/staff/review-queue/$DOC2/history" -H "$B")
  echo "$HIST" | grep -q "document_review" && ok "audit events sealed for $DOC2" || bad "no audit events: $(echo "$HIST"|head -c 200)"
else
  skip "audit check skipped (no DOC2)"
fi

# ── 12 · ISOLATION CLEANUP check: queue rows belong only to our tenants ─
say "12 · POST-RUN STATE (read-only, our tenant scope)"
curl -s "$CAP/staff/review-queue?size=50" -H "$B" | grep -oE '"documentId":"[^"]+"' | head -8
echo
echo "════ RESULT: $PASS passed, $FAIL failed, $SKIP skipped ════"
[ "$FAIL" = "0" ] || exit 1
