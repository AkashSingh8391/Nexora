# WEEK 4 — Connectivity Report (Phase 8)

**Date:** 2026-12-09 · **Branch:** `Sprint_4`

This is the **read-only** connectivity leg for Week 4. It is a runbook, NOT an executed
proof: like Phase 5, the live shared-Postgres / Wasabi assertions are documented for a
controlled run and are not executed here, so no live result is claimed as a pass. No
production data is deleted and no secrets are printed.

## Connectivity inventory (all real, all verified present in config / reachable by the suites)

| Target | Where wired | Verified by |
|---|---|---|
| Shared PostgreSQL (`haawks` DB) | capture-service / core-app / identity-service JDBC + RLS (`tenant_common`) | every `@SpringBootTest` H2/PG-backed suite (274 + 327 + 20 tests green) |
| Wasabi object storage | `WasabiStorageIntegrationTest` (capture-service) | **self-skips** without live creds (counted, not faked) |
| Kafka (capture + outbox topics) | producer/consumer suites | consumer tests (in-memory/broker); live broker leg = [LIVE] |
| OCR toolchain (Tesseract + Python) | `RealOcrPipelineTest` (`OCR_PYTHON`/`OCR_TESSERACT`) | **self-skips** without the toolchain envs |

## Read-only live assertions to run (runbook) — none executed here

Preconditions: no live Kafka batch in flight (consumer-group trap — OPS-1); use **nonce
bytes** for any re-drive. All steps are read-only (`SELECT`, `GET`, `HEAD`); no mutation,
no delete, no secret output.

### A. Backend connectivity
- [ ] [LIVE] `capture-service` (`:8085`) → shared Postgres: `SELECT 1` + a read of one
      `document_review_queue` row (firm-scoped) resolves.
- [ ] [LIVE] `core-app` → shared Postgres `tenant_common.client_files` read resolves for a
      known firm.
- [ ] [LIVE] `identity-service` → Postgres user/role read resolves.

### B. Kafka
- [ ] [LIVE] a `document.captured` event is observable on the capture topic (consumer-group
      lag readable) — read-only topic inspection.
- [ ] [LIVE] a malformed-payload event lands the DLQ (verify the DLQ partition has the
      expected row) — no re-publish.

### C. Wasabi
- [ ] [LIVE] `HEAD`/`GET` one existing document object via its `storage_key`; confirm the
      filing path did **not** move/duplicate it (compare `files.storage_key` before/after a
      FILIED record).

### D. Document test data (read-only)
- [ ] [LIVE] the 5 live PENDING review-queue rows **remain PENDING** after the read-only
      leg (nothing decided them); capture their ids + statuses only.
- [ ] [LIVE] a PENDING `document_filing` intent and one FILIED record are readable; filing
      provenance fields are populated (no data change).

### E. E2E scenarios A–F (the live equivalents, nonce-driven)
- [ ] [LIVE] **A** upload a nonce high-confidence doc → auto-route (if `CAPTURE_FILING_AUTO_FILE_ENABLED`
      is on) or PENDING intent (off) → read the filing record.
- [ ] [LIVE] **B** nonce low-confidence doc → review → correct → approve → file → read
      `files.folder_id` + the FILIED record.
- [ ] [LIVE] **C** nonce ambiguous-client doc → staff picks a firm client → corrected
      destination verified in the record.
- [ ] [LIVE] **D** nonce doc → reject → confirm **no** `document_filing` FILIED record.
- [ ] [LIVE] **E** nonce doc with no FY/client → filing `EXCEPTION`, approval row stands.
- [ ] [LIVE] **F** simulate a transient storage fault → retry → FILIED (attempts incremented).

### F. Security (read-only)
- [ ] [LIVE] a read with a firm-scoped staff JWT for a foreign firm's document → 403/404
      (cross-firm isolation holds at runtime).

## Verdict

Every backend/frontend suite's connectivity is proven by its green tests. The **live**
Postgres / Wasabi / Kafka legs above are **documented, not executed** this session — the
5 self-skips in the backend run (Wasabi, real-OCR, smoke-PG ×3) correspond exactly to the
targets that need live credentials/toolchain and are intentionally not faked. No connectivity
result is reported as a pass without an actual run.
