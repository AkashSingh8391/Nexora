# PHASE 5 — Live Connectivity Report

**Branch:** `Sprint_4` · **Date:** 2026-12-09 · **Target:** capture-service `:8085` → shared PostgreSQL

## Status: **NOT EXECUTED in this session** — read-only runbook, ready on request

The owner halted execution after implementation + tests were complete. The strictly-read-only live leg (GETs + auth negatives only; the 5 live PENDING rows stay PENDING; no decisions issued) was **not** run here. This document records the exact procedure, the expected results against the known live state, and the safety constraints. **No live queue row was mutated by any Phase-5 work.**

> **Why H2 already proves the logic:** the 17-test `ReviewStaffApiExtendedTest` exercises the entire new read surface against a real in-memory database with the real service/store/filter graph. The live leg adds only "it also works over the network against the shared PG." The decision flows are proven by the H2 MockMvc suites, not by mutating live data.

## Safety constraints (standing, verbatim where quoted)

- **Strictly read-only** (user-confirmed): GETs + auth negatives only. The 5 live PENDING rows stay PENDING. **No `/claim`, `/decision`, `/approve`, corrections, or filing calls against live data.**
- **Never trust tenant/firm from client input** — the live calls carry only the verified Bearer token; the backend binds tenant/firm/user from it. No `X-*` header is sent.
- Shared PostgreSQL via the gitignored `.env` / `/tmp/phase4-db-env.txt` — **never print secrets; never modify remote PG config.**
- **Consumer-group trap:** never run a capture-service `@SpringBootTest` while a live Kafka batch is in flight. The live leg below hits the *running service* over HTTP only; it does not start a test-context consumer.

## Known live state (from the Phase-4 verification run)

- Tenant `b8daa2b1-f01a-4ae8-8a8e-add86152d56e`, firm `511d555c-3360-4a1b-ab1e-1cb69bb1a177`.
- **5 PENDING review-queue rows** (all open):

| Short docId | Fixture | Matching | Note |
|---|---|---|---|
| `41d2d475…` | match14 | **AMBIGUOUS** | viyam client-file doc `bcffc156-…`; the alternatives list is visible on this one |
| `7d3c2f6b…` | cat2 (ENGAGEMENT_LETTER, 0.83) | — | **inbox doc** (NULL `client_file_id`) |
| `5e839bf9…` | match15 (0.71) | — | inbox doc |
| `5657bd19…` | match13 (0.70) | — | inbox doc |
| `76fd5d2b…` | match12 | UNMATCHED | inbox doc, no suggested client |

## Runbook (all read-only)

Setup (once):
```sh
# capture-service must be running with the new endpoints on :8085
# helper token file from the Phase-4 run (do NOT print its contents):
TOKEN_FILE=/tmp/haawks-owner-token          # Bearer for the tenant owner (write cap)
RO_TOKEN_FILE=/tmp/haawks-staff-ro-token    # optional: a read-only staff token
BASE=http://localhost:8085/api/v1/staff
```

### A. Auth negatives (run these first; they must fail BEFORE any row read)

```sh
# A1 no token → 401
curl -si "$BASE/review-queue" | head -1                 # expect: HTTP/1.1 401
# A2 garbage token → 401
curl -si "$BASE/review-queue" -H "Authorization: Bearer junk" | head -1   # 401
# A3 cross-firm token → 403 (the acting firm owns no items → fail-closed)
curl -si "$BASE/review-queue" -H "Authorization: $OTHER_FIRM_TOKEN" | head -1  # 403 UNAUTHORIZED_REVIEWER
```

### B. The paged worklist + every filter

```sh
# B1 open worklist (default PENDING+IN_REVIEW), paged
curl -s "$BASE/review-queue" -H "Authorization: $TOKEN_FILE" \
  | python3 -c 'import sys,json;d=json.load(sys.stdin);print("total",d["total"],"size",d["size"],"items",len(d["items"]));[print(r["documentId"][:8],r["status"],r["classificationConfidence"],r["clientMatchingConfidence"],r["suggestedClientName"]) for r in d["items"]]'
#   expect: total 5, items carry resolved clientNames, both confidences separate

# B2 a filter that narrows (reason substring; docType exact; client id; minConfidence either-scale; from/to)
curl -s "$BASE/review-queue?reason=LOW_MATCHING_CONFIDENCE" -H "Authorization: $TOKEN_FILE" | python3 -c 'import sys,json;print("reason-filter total",json.load(sys.stdin)["total"])'
curl -s "$BASE/review-queue?minConfidence=0.95" -H "Authorization: $TOKEN_FILE" | python3 -c 'import sys,json;print("minconf total",json.load(sys.stdin)["total"])'
curl -s "$BASE/review-queue?status=PENDING&page=0&size=3" -H "Authorization: $TOKEN_FILE" | python3 -c 'import sys,json;print("paged size3 items",len(json.load(sys.stdin)["items"]))'

# B3 the firm's live client-name map (the Client-filter source)
curl -s "$BASE/review-queue/clients" -H "Authorization: $TOKEN_FILE" | python3 -c 'import sys,json;m=json.load(sys.stdin);print("clients",len(m));print({k[:8]:v for k,v in list(m.items())[:5]})'
```

### C. The six per-document detail reads (against one live PENDING doc)

Pick the AMBIGUOUS one (`41d2d475…`) to see the alternatives:
```sh
DOC=41d2d475            # full doc id from B1
for suffix in document ocr-text metadata classification history; do
  echo "── $suffix"; curl -s "$BASE/review-queue/$DOC/$suffix" -H "Authorization: $TOKEN_FILE" | head -c 400; echo;
done
#   document      → originalName/mimeType/sizeBytes/inGeneralInbox + resolved suggestedClientName
#   ocr-text      → status + combinedText (the latest extraction)
#   metadata      → parsed fields + provenance
#   classification→ matchingStatus AMBIGUOUS + clientMatching.candidates[] (the alternatives)
#   history       → document_review.* trail, newest first
```

### D. Inline preview bytes (the capture-native path)

```sh
# D1 an inbox doc (NULL client_file_id) — proves inbox docs preview through capture
curl -s "$BASE/review-queue/7d3c2f6b.../preview" -H "Authorization: $TOKEN_FILE" -o /tmp/preview-inbox.bin
file /tmp/preview-inbox.bin ; stat -c %s /tmp/preview-inbox.bin
# D2 the viyam client-file doc (AMBIGUOUS)
curl -s "$BASE/review-queue/41d2d475.../preview" -H "Authorization: $TOKEN_FILE" -o /tmp/preview-viyam.bin
file /tmp/preview-viyam.bin ; stat -c %s /tmp/preview-viyam.bin
# D3 negative: a doc id with no queue row → 404 (admission is the queue item)
curl -si "$BASE/review-queue/does-not-exist/preview" -H "Authorization: $TOKEN_FILE" | head -1   # 404
```

### E. Read-only role uses the whole read surface; a write is refused

```sh
# E1 read-only staff token → 200 on every read in §B/§C/§D
# E2 the same read-only token → 403 on a decision (proves the write gate live; NO decision is issued)
curl -si -X POST "$BASE/review-queue/$DOC/decision" -H "Authorization: $RO_TOKEN_FILE" \
  -H "Content-Type: application/json" -d '{"decision":"REJECTED","notes":"must-403"}' | head -1
#   expect: 403 UNAUTHORIZED_REVIEWER (row stays PENDING — nothing was written)
```

### F. Post-run assertion

```sh
# The 5 rows are still PENDING — no decision was recorded:
# (read-only DB check via /tmp/phase4-psql.sh; no secret in output)
/tmp/phase4-psql.sh "SELECT status, count(*) FROM tenant_common.document_review_queue WHERE firm_id='511d555c-3360-4a1b-ab1e-1cb69bb1a177' GROUP BY status;"
#   expect: PENDING = 5   (unchanged)
```

## Expected outcome if run

- All §B/§C/§D reads return 200 with the live database-backed payloads (the 5 open rows, resolved client names, the AMBIGUOUS alternatives, inline preview bytes for both an inbox doc and a client-file doc).
- §A/§E negatives return 401/403 as the H2 suites already prove.
- §F confirms **PENDING = 5** — the live queue was not mutated.

If any read returns 5xx, or §F shows a row no longer PENDING, stop and report — do not attempt to "fix" it by re-running writes.
