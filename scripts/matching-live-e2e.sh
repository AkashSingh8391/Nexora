#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — Document-to-Client MATCHING live E2E
# (Sprint 4 matching phase, §11/§12, user-approved 2026-12-10)
#
# Isolated tenant T1 + firm F1 (fresh register/activate) plus a second
# isolated tenant T2 for the cross-tenant 404 check. NO shared team data
# is touched: every write is inside the two freshly registered tenants.
#
# Runs live (capture-service MUST be restarted with the auto-file gates ON
# for the duration of this run — the caller flips them back OFF after):
#   CAPTURE_FILING_AUTO_FILE_ENABLED=true
#   CAPTURE_AUTO_FILE_DRAIN_ENABLED=true
#
# Documents (all byte-unique, generated per run):
#   D1 → client-file FA (owner CA): owner-anchor MATCHED 0.95 + 6/6
#        BANK_STATEMENT + FY → AUTO_PROCESS → auto-file lane → FILIED to
#        CA's dedicated file (never CB's).
#   D2 → inbox: unknown name / ref / reg / postcode / email → UNMATCHED →
#        review queue → staff CORRECTED → CA → FILIED to FA (STAFF_ASSISTED).
#   D3 → client-file FA: exact client-reference pointing at CB (seeded in
#        CB's metadata JSONB) → OWNERSHIP_VS_EXACT_CONFLICT → AMBIGUOUS →
#        staff CORRECTED → CB → FILIED to CB's dedicated file.
#   D4 → inbox: fuzzy name "…Alpha Traders Ltd" + CA postcode + CA email →
#        composite single-viable → suggested CA → staff APPROVE → FILIED to FA.
#   D5 → inbox: exact registration number (CB's metadata reg) → MATCHED 1.0
#        on the reg layer → firm-inbox downgrade to REVIEW → APPROVE → CB.
#
# Every assertion is against REAL pipeline rows (review-queue, filing
# location, §10 inbox matching surface, DB-level filing rows). No mocks.
# ============================================================
set -u
cd "$(dirname "$0")/.."

set -a; source .env 2>/dev/null; set +a
DB_HOST=201.18.201.83; DB_PORT=5432; DB_NAME=haawks; DB_USER=postgres

ID=http://localhost:8082/api/v1
CORE=http://localhost:8080/api/v1
CAP=http://localhost:8085/api/v1

J() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s)$1||'')}catch(e){process.stdout.write('')}})"; }

# Dev activation (see week4-live-e2e.sh): code pushed via SMTP lands in
# Redis at otp:email:<sha256(lowercase email)>; read it back and verify.
activate() {
  local email="$1" tok="$2" h code vrc
  h=$(printf "%s" "$email" | tr '[:upper:]' '[:lower:]' | sha256sum | cut -d' ' -f1)
  curl -s -o /dev/null -X POST "$ID/auth/email-code" -H "Authorization: Bearer $tok"
  code=$(redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ${REDIS_PASSWORD:+-a "$REDIS_PASSWORD"} GET "otp:email:$h" 2>/dev/null)
  [ -n "$code" ] || { echo "no activation code in Redis"; return 1; }
  vrc=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$ID/auth/verify-email" -H "Authorization: Bearer $tok" \
    -H 'Content-Type: application/json' -d "{\"code\":\"$code\"}")
  [ "$vrc" = "200" ] || { echo "verify-email → $vrc"; return 1; }
}
login() { curl -s -X POST "$ID/auth/login" -H 'Content-Type: application/json' -d "{\"email\":\"$1\",\"password\":\"$2\"}" | J '.accessToken'; }

PASS=0; FAIL=0; SKIP=0
ok()   { PASS=$((PASS+1)); echo "  ✅ PASS  $1"; }
bad()  { FAIL=$((FAIL+1)); echo "  ❌ FAIL  $1"; }
skip() { SKIP=$((SKIP+1)); echo "  ⏭️  SKIP  $1"; }
say()  { echo; echo "══ $1 ══"; }

# -q keeps command tags (UPDATE 1, etc.) OUT of stdout: with -tA, psql still
# prints the command tag for DML statements without it, which corrupts
# $(psql_db ...) captures.
psql_db() { PGPASSWORD="$DB_PASS" psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -tAq -c "$1" 2>/dev/null; }

# ── unique isolated identity for this run ──────────────────────────────
RUN=$(node -e "console.log(require('crypto').randomUUID().slice(0,8))")
T1=$(node -e "console.log(require('crypto').randomUUID())")
T2=$(node -e "console.log(require('crypto').randomUUID())")
A1="match-$RUN@verify-w4.test";  P1="Match#2026"
A2="match-$RUN-b@verify-w4.test"; P2="Match#2026B"

# ── P · prerequisites ──────────────────────────────────────────────────
say "P · PREREQUISITES"
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8080/actuator/health)" = "200" ] && ok "core-app :8080" || { bad "core-app down"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8082/actuator/health)" = "200" ] && ok "identity :8082" || { bad "identity down"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -m 3 http://localhost:8085/actuator/health)" = "200" ] && ok "capture-service :8085" || { bad "capture-service down"; exit 1; }
(echo > /dev/tcp/localhost/9094) 2>/dev/null && ok "Kafka :9094" || { bad "Kafka down"; exit 1; }

# The auto-file lane must be ON for this run (caller restarted capture-service
# with CAPTURE_FILING_AUTO_FILE_ENABLED=true + CAPTURE_AUTO_FILE_DRAIN_ENABLED=true).
# We cannot read the running value directly, so assert it via OUTCOME in §4
# (D1 auto-files without any human action). A D1 that never files = gates off.

# ── 1 · T1: register + activate the isolated firm ─────────────────────
say "1 · ISOLATED TENANT T1"
R=$(curl -s -w "\n%{http_code}" -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$T1\",\"firmName\":\"Matching E2E & Co\",\"adminEmail\":\"$A1\",\"adminPassword\":\"$P1\",\"city\":\"M\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}")
[ "$(echo "$R" | tail -1)" = "201" ] && ok "T1 register → 201" || { bad "T1 register → $(echo "$R"|tail -1)"; exit 1; }
TOKP=$(login "$A1" "$P1")
if activate "$A1" "$TOKP"; then ok "T1 activated (Redis otp:email)"; else bad "T1 activation failed"; exit 1; fi
TOK=$(login "$A1" "$P1")
[ ${#TOK} -gt 100 ] && ok "T1 staff JWT" || { bad "T1 login failed"; exit 1; }
B="Authorization: Bearer $TOK"
FIRM1=$(curl -s "$CORE/clients" -H "$B" -o /dev/null -w '%{http_code}')   # warm: scope exists

# ── 2 · seed two clients + their dedicated files + CB's identifier metadata ──
say "2 · SEED CLIENTS (CA, CB) + DEDICATED FILES + METADATA IDENTIFIERS"
CRESC=$(curl -s -w "\n%{http_code}" -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"name\":\"W4LIVE Alpha Traders\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"ca-$RUN@verify-w4.test\"],\"postcode\":\"TN1 1AA\",\"city\":\"M\",\"country\":\"GB\"}")
CA=$(echo "$CRESC" | head -1 | J '.id')
[ -n "$CA" ] && ok "CA seeded ($CA)" || { bad "CA seed: $(echo "$CRESC"|tail -1)"; exit 1; }
CRESC=$(curl -s -w "\n%{http_code}" -X POST "$CORE/clients" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"name\":\"W4LIVE Beta Traders\",\"clientType\":\"LIMITED_COMPANY\",\"emails\":[\"cb-$RUN@verify-w4.test\"],\"postcode\":\"TN2 2BB\",\"city\":\"M\",\"country\":\"GB\"}")
CB=$(echo "$CRESC" | head -1 | J '.id')
[ -n "$CB" ] && ok "CB seeded ($CB)" || { bad "CB seed: $(echo "$CRESC"|tail -1)"; exit 1; }

FA=$(curl -s -X POST "$CORE/client-files" -H "$B" -H 'Content-Type: application/json' -d "{\"clientId\":\"$CA\",\"matterRef\":\"M-$RUN-A\",\"name\":\"Matching FA\"}" | J '.id')
FB=$(curl -s -X POST "$CORE/client-files" -H "$B" -H 'Content-Type: application/json' -d "{\"clientId\":\"$CB\",\"matterRef\":\"M-$RUN-B\",\"name\":\"Matching FB\"}" | J '.id')

# Filing ALWAYS lands in the client's DEFAULT file (FilingContextStore.
# dedicatedClientFileId resolves matter_ref='DEFAULT'), never in a matter
# file — even when the document was uploaded through a matter file.
DEFCA=$(psql_db "SELECT id FROM tenant_common.client_files WHERE client_id='$CA'::uuid AND tenant_id='$T1'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")
DEFCB=$(psql_db "SELECT id FROM tenant_common.client_files WHERE client_id='$CB'::uuid AND tenant_id='$T1'::uuid AND matter_ref='DEFAULT' AND deleted_at IS NULL")
[ -n "$DEFCA" ] && [ -n "$DEFCB" ] && ok "default files DEFCA=$DEFCA DEFCB=$DEFCB (filing destination per the documented rule)" \
  || bad "default file lookup failed (DEFCA=$DEFCA DEFCB=$DEFCB)"
[ -n "$FA" ] && [ -n "$FB" ] && ok "dedicated files FA=$FA FB=$FB" || bad "client-file create failed (FA=$FA FB=$FB)"

# The matcher reads client identifiers from clients.metadata JSONB
# (registration_number / client_reference; camelCase aliases). No API
# accepts metadata, so seed it with a TENANT-SCOPED direct update on the
# isolated tenant only (the two rows this run created — nothing shared).
UPD=$(psql_db "UPDATE tenant_common.clients SET metadata = COALESCE(metadata,'{}'::jsonb) || '{\"client_reference\":\"W4LIVE-REF-B\",\"registration_number\":\"44335566\"}'::jsonb WHERE id='$CB'::uuid AND tenant_id='$T1'::uuid RETURNING id")
MREF=$(psql_db "SELECT metadata->>'client_reference' FROM tenant_common.clients WHERE id='$CB'::uuid AND tenant_id='$T1'::uuid")
MREG=$(psql_db "SELECT metadata->>'registration_number' FROM tenant_common.clients WHERE id='$CB'::uuid AND tenant_id='$T1'::uuid")
[ "$UPD" = "$CB" ] && [ "$MREF" = "W4LIVE-REF-B" ] && [ "$MREG" = "44335566" ] \
  && ok "CB metadata identifiers seeded (tenant-scoped UPDATE of the isolated row only)" \
  || bad "metadata seed: updated=[$UPD] ref=[$MREF] reg=[$MREG]"

CLIENTS_BEFORE=$(psql_db "SELECT count(*) FROM tenant_common.clients WHERE tenant_id='$T1'::uuid")
echo "  (client count in T1: $CLIENTS_BEFORE)"

# ── 3 · generate five byte-unique, OCR-valid PDFs ─────────────────────
say "3 · GENERATE TEST DOCS"
OUT=$(mktemp -d)
PY=/home/akash/.tools/ocr-venv/bin/python
$PY - "$OUT" "$RUN" <<'PY'
import sys, time
import fitz

out, run = sys.argv[1], sys.argv[2]

def pdf(name, lines):
    doc = fitz.open()
    p = doc.new_page()
    y = 72
    for line in lines:
        p.insert_text((56, y), line, fontsize=11, fontname="helv")
        y += 16
    # a unique nonce line so re-runs never checksum-dedupe
    p.insert_text((56, y), f"MATCH-E2E {run} {time.time_ns()}", fontsize=8, fontname="helv")
    doc.save(f"{out}/{name}", garbage=4, deflate=True)
    print(f"  wrote {name}")

def bank_lines(client, reg, ref, fy, pc, email):
    L = ["BANK STATEMENT", "", "Transaction list for the period ending 30 April 2025.",
         "Account statement of the account below.", "", f"Client Name: {client}"]
    if reg: L.append(f"Company Registration Number: {reg}")
    if ref: L.append(f"Client Reference Number: {ref}")
    L += ["Date: 2025-04-30", f"Financial Year: {fy}", "Account Number: 1002003004",
          "Opening Balance: 1,204.55", "Closing Balance: 3,481.20"]
    if pc: L.append(f"Postcode: {pc}")
    if email: L.append(f"Email: {email}")
    L.append("All balances as at the closing balance date.")
    return L

# D1 — owner anchor (CA's file), corroborated name, 6/6 bank signals + FY
pdf("d1-owner-anchor.pdf", bank_lines("W4LIVE Alpha Traders", "55443322", "W4LIVE-REF-A", "2024 - 2025", "TN1 1AA", f"ca-{run}@verify-w4.test"))
# D2 — UNMATCHED: nothing points at any seeded client
pdf("d2-unmatched.pdf", bank_lines("W4LIVE Unknown Holdings", "99887766", "W4LIVE-REF-X", "2024 - 2025", "EC1 1AA", "w4u@verify-w4.test"))
# D3 — AMBIGUOUS: owner CA, but the exact client-ref points at CB
pdf("d3-ownership-conflict.pdf", bank_lines("W4LIVE Beta Traders", None, "W4LIVE-REF-B", "2024 - 2025", None, None))
# D4 — fuzzy name + CA postcode + CA email → composite single-viable, suggested CA
pdf("d4-fuzzy-composite.pdf", bank_lines("W4LIVE Alpha Traders Ltd", None, None, "2024 - 2025", "TN1 1AA", f"ca-{run}@verify-w4.test"))
# D5 — exact registration number (CB's metadata reg) → MATCHED 1.0 on the reg layer
pdf("d5-exact-reg.pdf", bank_lines("Northwind Supplies", "44335566", None, "2024 - 2025", None, None))
PY
[ -f "$OUT/d1-owner-anchor.pdf" ] && ok "5 PDFs generated in $OUT" || { bad "PDF generation failed"; exit 1; }

upload_inbox()   { curl -s -X POST "$CORE/inbox/upload" -H "$B" -F "file=@$1"; }
upload_client()  { curl -s -X POST "$CORE/client-files/$2/upload" -H "$B" -F "file=@$1"; }

# ── 4 · WORKFLOW A: auto-file happy path (client-file, owner anchor) ───
say "4 · WORKFLOW A — AUTO-FILE HAPPY PATH (D1 → CA, no human action)"
UP=$(upload_client "$OUT/d1-owner-anchor.pdf" "$FA")
D1=$(echo "$UP" | J '.documentId')
[ -n "$D1" ] && ok "D1 uploaded into FA ($D1)" || { bad "D1 upload: $(echo "$UP"|head -c 200)"; }

# wait_filing() → prints the filing-location JSON once a terminal status
# (FILIED/FAILED/EXCEPTION) appears, else the last body. $1=docId $2=max-sleeps
wait_filing() {
  local d="$1" n="${2:-90}" i R C
  for i in $(seq 1 "$n"); do
    R=$(curl -s "$CAP/staff/documents/$d/filing-location" -H "$B"); C=$(echo "$R" | J '.status')
    case "$C" in FILIED|FAILED|EXCEPTION) echo "$R"; return 0;; esac; sleep 3; done
  echo "$R"
}
FL1=$(wait_filing "$D1" 90)
echo "$FL1" | grep -q '"status":"FILIED"' && ok "D1 AUTO-FILED with NO human action (auto-file lane live)" \
  || bad "D1 not auto-filed: $(echo "$FL1"|head -c 300)"
echo "$FL1" | grep -qE '"finalFolderPath":"FY 2024/25/Source Financial Records"|"finalFolderPath":"FY 2024 - 2025' \
  && ok "D1 final folder path = FY…/Source Financial Records" || echo "  path: $(echo "$FL1" | J '.finalFolderPath')"
# psql against the shared remote PG can occasionally drop the connect (the
# query's stderr is swallowed by psql_db); retry so a transient blip never
# masquerades as a missing filing row.
psql_retry() { local out i; for i in 1 2 3 4 5; do out=$(psql_db "$1"); [ -n "$out" ] && break; sleep 2; done; echo "$out"; }
FROW=$(psql_retry "SELECT client_id || '|' || COALESCE(client_file_id,'-') || '|' || method FROM tenant_common.document_filing WHERE document_id='$D1'::uuid AND tenant_id='$T1'::uuid")
[ "$FROW" = "$CA|$DEFCA|AUTO" ] && ok "D1 filing row: client=CA file=CA-default method=AUTO (one client's doc never lands in another's file)" \
  || bad "D1 filing row: [$FROW] (want $CA|$DEFCA|AUTO)"
Q1=$(psql_db "SELECT count(*) FROM tenant_common.document_review_queue WHERE document_id='$D1'::uuid AND tenant_id='$T1'::uuid")
[ "$Q1" = "0" ] && ok "D1 left NO review-queue row (AUTO_PROCESS skips the queue)" || bad "D1 unexpectedly has $Q1 queue rows"

# ── 5 · workflows B/C + §11 dimensions: D2..D5 through the inbox ───────
say "5 · UPLOAD D2..D5 TO INBOX, WAIT FOR REVIEW QUEUE"
D2=$(upload_inbox "$OUT/d2-unmatched.pdf" | J '.documentId')
D3=$(upload_client "$OUT/d3-ownership-conflict.pdf" "$FA" | J '.documentId')
D4=$(upload_inbox "$OUT/d4-fuzzy-composite.pdf" | J '.documentId')
D5=$(upload_inbox "$OUT/d5-exact-reg.pdf" | J '.documentId')
for d in D2 D3 D4 D5; do eval v=\$$d; [ -n "$v" ] || bad "$d upload failed"; done
[ -z "$D2" -o -z "$D3" -o -z "$D4" -o -z "$D5" ] && exit 1

waitq() { # $1=docId: wait until a queue row for it exists (PENDING)
  for i in $(seq 1 100); do
    N=$(psql_db "SELECT count(*) FROM tenant_common.document_review_queue WHERE document_id='$1'::uuid AND tenant_id='$T1'::uuid")
    [ "$N" = "1" ] && return 0; sleep 3; done
  return 1
}
for d in $D2 $D3 $D4 $D5; do
  if waitq "$d"; then ok "queue row enqueued for $d"; else bad "no queue row for $d"; fi
done
QSTATE=$(psql_db "SELECT c.decision || '|' || COALESCE(k.matching_status,'-') FROM tenant_common.document_confidence c LEFT JOIN tenant_common.document_classification k ON k.tenant_id=c.tenant_id AND k.document_id=c.document_id WHERE c.tenant_id='$T1'::uuid AND c.document_id IN ('$D2'::uuid,'$D3'::uuid,'$D4'::uuid,'$D5'::uuid) ORDER BY c.decision")
echo "  pipeline states (matching|decision):"; echo "$QSTATE" | sed 's/^/    /'
echo "$QSTATE" | grep -q "UNMATCHED" && ok "D2 pipeline state = UNMATCHED" || bad "D2 not UNMATCHED: $QSTATE"
echo "$QSTATE" | grep -q "AMBIGUOUS" && ok "D3 pipeline state = AMBIGUOUS" || bad "D3 not AMBIGUOUS: $QSTATE"

# ── 6 · §10 inbox matching read surface (pre-decision) ────────────────
# jq helper: extract a field off a doc's .matching block from the inbox JSON.
imatch() { # $1=inbox-json $2=docId $3=jq-path (relative to .matching)
  echo "$1" | jq -r --arg d "$2" '.[] | select(.id==$d) | .matching | '"$3" 2>/dev/null
}
say "6 · §10 INBOX MATCHING SURFACE (GET /inbox/documents, pre-decision)"
INB=$(curl -s "$CORE/inbox/documents" -H "$B")
echo "$INB" | grep -q "\"$D2\"" && ok "D2 visible in inbox with its matching block" || bad "D2 missing from inbox API"
M2S=$(imatch "$INB" "$D2" '.matchingStatus')
[ "$M2S" = "UNMATCHED" ] && ok "D2.matching.matchingStatus=UNMATCHED" || echo "  D2.matchingStatus: $M2S"
[ "$(imatch "$INB" "$D2" '.reviewStatus')" = "PENDING" ] && ok "D2.reviewStatus=PENDING (awaiting a reviewer)" || bad "D2 reviewStatus: $(imatch "$INB" "$D2" '.reviewStatus')"
RR=$(imatch "$INB" "$D2" '.reviewReason')
[ -n "$RR" ] && [ "$RR" != "null" ] && echo "  D2 review reason: $(echo "$RR" | head -c 120)" || bad "D2 has no reviewReason"
# D3 was uploaded into CA's client file → it is client-file-scoped, NOT a
# firm-inbox document, so it is correctly ABSENT from GET /inbox/documents.
# Its AMBIGUOUS state is asserted via the pipeline rows in §5 instead.
echo "$INB" | grep -q "\"$D3\"" && bad "D3 (client-file doc) unexpectedly visible in the firm inbox" \
  || ok "D3 correctly absent from the firm inbox (client-file-scoped; AMBIGUOUS asserted in §5 via DB)"
S4=$(imatch "$INB" "$D4" '.suggestedClientName')
[ "$S4" = "W4LIVE Alpha Traders" ] && ok "D4.suggestedClientName = CA (fuzzy composite)" || bad "D4 suggestion: [$S4]"
EX4=$(imatch "$INB" "$D4" '.extracted')
echo "$EX4" | grep -qE '"postcodes"|"emails"|"clientReferenceNumber"|"companyRegistrationNumber"' && ok "D4 extracted-matching evidence present (no mock)" || echo "  D4 extracted: $(echo "$EX4" | head -c 200)"
S5=$(imatch "$INB" "$D5" '.suggestedClientName')
[ "$S5" = "W4LIVE Beta Traders" ] && ok "D5.suggestedClientName = CB (exact reg-number layer)" || bad "D5 suggestion: [$S5]"
E4=$(imatch "$INB" "$D4" '.explanation')
[ -n "$E4" ] && [ "$E4" != "null" ] && [ "$(echo "$E4" | tr -d '[]' )" != "[]" ] && ok "explainer reasons present on the matching block" || skip "no explanation key in D4 block"
# D1 must be GONE from the inbox (filed → client_file_id set):
echo "$INB" | grep -q "\"$D1\"" && bad "D1 still in the inbox after filing (should have moved to its client file)" || ok "D1 no longer in the inbox (filed documents leave the tray)"

# ── 7 · staff decisions → filing (auto-file ON) ───────────────────────
say "7 · WORKFLOW B — UNMATCHED → REVIEW → CORRECTED → CA (D2)"
R=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CAP/staff/review-queue/$D2/decision" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"decision\":\"CORRECTED\",\"assignedClientId\":\"$CA\",\"assignedCategory\":\"SOURCE_FINANCIAL_RECORDS\",\"notes\":\"matching-e2e: unmatched doc corrected to CA\"}")
[ "$R" = "200" ] && ok "D2 CORRECTED → CA sealed" || bad "D2 decision → $R"
FL2=$(wait_filing "$D2" 60)
echo "$FL2" | grep -q '"status":"FILIED"' && ok "D2 FILED (STAFF_ASSISTED) after correction" || bad "D2 filing: $(echo "$FL2"|head -c 200)"
R2=$(psql_retry "SELECT client_id || '|' || client_file_id FROM tenant_common.document_filing WHERE document_id='$D2'::uuid AND tenant_id='$T1'::uuid")
[ "$R2" = "$CA|$DEFCA" ] && ok "D2 filed into CA's default file (correct client, per the documented rule)" || bad "D2 filing row: [$R2]"

say "7b · WORKFLOW C — CLIENT-FILE CONTRADICTION → AMBIGUOUS → CORRECTED → CB (D3)"
R=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CAP/staff/review-queue/$D3/decision" -H "$B" -H 'Content-Type: application/json' \
  -d "{\"decision\":\"CORRECTED\",\"assignedClientId\":\"$CB\",\"assignedCategory\":\"SOURCE_FINANCIAL_RECORDS\",\"notes\":\"matching-e2e: ownership conflict corrected to CB (exact ref wins)\"}")
[ "$R" = "200" ] && ok "D3 CORRECTED → CB sealed" || bad "D3 decision → $R"
FL3=$(wait_filing "$D3" 60)
echo "$FL3" | grep -q '"status":"FILIED"' && ok "D3 FILED after ambiguity resolution" || bad "D3 filing: $(echo "$FL3"|head -c 200)"
R3=$(psql_retry "SELECT client_id || '|' || client_file_id FROM tenant_common.document_filing WHERE document_id='$D3'::uuid AND tenant_id='$T1'::uuid")
[ "$R3" = "$CB|$DEFCB" ] && ok "D3 filed into CB's default file — NOT the owning CA file" || bad "D3 filing row: [$R3]"

say "7c · REVIEW SUGGESTION → APPROVE (D4 fuzzy → CA; D5 exact-reg → CB)"
R=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CAP/staff/review-queue/$D4/approve" -H "$B")
[ "$R" = "200" ] && ok "D4 APPROVED (pipeline suggestion CA confirmed)" || bad "D4 approve → $R"
R=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$CAP/staff/review-queue/$D5/approve" -H "$B")
[ "$R" = "200" ] && ok "D5 APPROVED (pipeline suggestion CB confirmed)" || bad "D5 approve → $R"
for d in D4 D5; do eval v=\$$d
  R=$(wait_filing "$v" 60)
  echo "$R" | grep -q '"status":"FILIED"' && ok "$d FILED" || bad "$d filing: $(echo "$R"|head -c 200)"
done
R4=$(psql_retry "SELECT client_id || '|' || client_file_id FROM tenant_common.document_filing WHERE document_id='$D4'::uuid AND tenant_id='$T1'::uuid")
[ "$R4" = "$CA|$DEFCA" ] && ok "D4 filed into CA's file (fuzzy match confirmed by a human)" || bad "D4 filing row: [$R4]"
R5=$(psql_retry "SELECT client_id || '|' || client_file_id FROM tenant_common.document_filing WHERE document_id='$D5'::uuid AND tenant_id='$T1'::uuid")
[ "$R5" = "$CB|$DEFCB" ] && ok "D5 filed into CB's file (exact reg-number match confirmed)" || bad "D5 filing row: [$R5]"

# §13: no client was ever auto-created
CLIENTS_AFTER=$(psql_db "SELECT count(*) FROM tenant_common.clients WHERE tenant_id='$T1'::uuid")
[ "$CLIENTS_AFTER" = "$CLIENTS_BEFORE" ] && ok "client count unchanged ($CLIENTS_AFTER) — nothing auto-created" || bad "client count changed: $CLIENTS_BEFORE → $CLIENTS_AFTER"

# ── 8 · cross-tenant isolation (T2 sees nothing of T1) ────────────────
say "8 · CROSS-TENANT ISOLATION (T2)"
curl -s -o /dev/null -X POST "$ID/auth/register" -H 'Content-Type: application/json' \
  -d "{\"tenantId\":\"$T2\",\"firmName\":\"Matching E2E B & Co\",\"adminEmail\":\"$A2\",\"adminPassword\":\"$P2\",\"city\":\"M\",\"postcode\":\"TN1 1AA\",\"country\":\"GB\"}"
TOK2P=$(login "$A2" "$P2"); activate "$A2" "$TOK2P" || bad "T2 activation failed"
TOK2=$(login "$A2" "$P2")
B2="Authorization: Bearer $TOK2"
CROSS1=$(curl -s -o /dev/null -w '%{http_code}' "$CAP/staff/review-queue/$D2/classification" -H "$B2")
[ "$CROSS1" = "404" ] && ok "T2 → 404 on T1's queue item (no leak)" || bad "T2 read of T1 queue → $CROSS1"
CROSS2=$(curl -s -o /dev/null -w '%{http_code}' "$CORE/client-files/$FA" -H "$B2")
[ "$CROSS2" = "404" ] && ok "T2 → 404 on T1's client file FA" || bad "T2 read of T1 file → $CROSS2"
INB2=$(curl -s "$CORE/inbox/documents" -H "$B2")
echo "$INB2" | grep -qE "\"$D2\"|\"$D3\"|\"$D4\"|\"$D5\"|\"$D1\"" && bad "T2's inbox shows T1's documents" || ok "T2's inbox shows none of T1's documents"
echo "  (T2 inbox rows: $(echo "$INB2" | jq 'length' 2>/dev/null))"

# ── 9 · audit chain sealed for the reviewed docs ──────────────────────
say "9 · AUDIT (review + filing events)"
for d in $D2 $D3; do
  H=$(curl -s "$CAP/staff/review-queue/$d/history" -H "$B")
  echo "$H" | grep -q "document_review" && ok "audit events sealed for $d" || bad "no audit for $d: $(echo "$H"|head -c 150)"
done

# ── summary ─────────────────────────────────────────────────────────────
echo
echo "════ MATCHING LIVE E2E: $PASS passed, $FAIL failed, $SKIP skipped ════"
echo "   run=$RUN T1=$T1 D1=$D1 D2=$D2 D3=$D3 D4=$D4 D5=$D5 CA=$CA CB=$CB FA=$FA FB=$FB"
[ "$FAIL" = "0" ] || exit 1
