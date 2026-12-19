# PHASE 2 — Kafka & Document-Capture Connectivity: Test Cases

Live-broker test battery. **All cases run against the real P1 Kafka broker (`nexora-p1-kafka`, `localhost:9094`)** — not embedded Kafka. "Real" here = real services (identity/core-app/capture-service), real team PG/Redis/Wasabi, real API calls, real outbox rows, real consumer-group commits, real wire records.

Execution evidence: `PHASE_2_TEST_EXECUTION_REPORT.md` · Connectivity matrix: `PHASE_2_CONNECTIVITY_REPORT.md`.

**Conventions**
- Throwaway test firm per session (registered via the public API; tenant id `1e95d2e7-5ac9-4c91-8e06-50a5d88f6c52` in this run). No production data touched; no deletes of existing rows.
- Wire inspection via a raw `kafka-clients` reader (`KafkaRead`) and `document_processing_jobs`/`outbox_events` queries via a read-only JDBC helper. Consumer restart = stop the service JVM; broker restart = stop/start the container (its topic log segments survive on-disk volume; offsets verified before/after).
- Payload contract = `com.nexora.shared.event.DocumentCapturedEvent` (java-shared). Task text lists `fileName`; the contract instead carries `storageKey`/`contentType`/`fileSize` — **existing contract governs** (see F-2 in the implementation report).

| # | Test (per task §5) | How it was driven | PASS criterion |
|---|---|---|---|
| T1 | **Broker connection** | P1 container up; core-app producer + capture-service consumers bind to `localhost:9094`; `kafka-broker-api-versions` answers | All three services reach the broker; no connection errors |
| T2 | **Topic availability** | `kafka-topics --list` on the live broker | `nexora.documents.captured` exists (1 partition, RF=1) |
| T3 | **Producer connectivity (upload → outbox → Kafka → delivery)** | Real API: register → activate → create client → create matter → `POST /api/v1/client-files/{cf}/upload` (multipart). Flag on. | HTTP 201 `captureStatus=CAPTURED`; `outbox_events` row → `SENT`; wire record with the event's stable id appears on the topic (independent read) |
| T4 | **Consumer connectivity (connect/subscribe/receive/validate/context/dedupe/jobs/retries)** | capture-service `@KafkaListener` group `capture-service`; events T3/T5/T8/T9/T10 | Log "Subscribed to topic(s)" + partition assignment; each valid event creates exactly one `document_processing_jobs` row; owner + sha re-validated; PROCESSED with `verified_sha256` = fetched-bytes hash; tenant/firm bound for the job |
| T5 | **Duplicate event handling** | Republish the **exact** T3 record (same key `f88d1560…`) to the live topic | Consumer commits the replayed offset; **still exactly one** job row; no second fetch/re-process (UNIQUE(tenant,event) → Duplicate → skip) |
| T6 | **Invalid event → DLQ** | Three bad records produced to the topic: (a) `this is not json at all`, (b) `{"eventType":"DOCUMENT_CAPTURED"}` (missing keys), (c) blank required keys | Each: WARN in consumer log with topic/offset/reason; DLQ topic auto-created; 3 records in `nexora.documents.dlq` (key = source topic); main consumer commits past them, no loop |
| T7 | **Broker restart** | `docker stop nexora-p1-kafka` → publish attempt fails (`TimeoutException`), `docker start` → publish + new event | Producer fails loudly while down (no silent loss); after restart, produce succeeds and consumer reconnects + processes |
| T8 | **Consumer restart** | Stop capture-service JVM while topic has unconsumed events; restart; produce new event | On restart: re-subscribe + resume from committed offset; post-restart event → new job → PROCESSED |
| T9 | **Failed message — ownership (tenant/firm context propagation)** | Valid event, real document, **forged `firmId`** (another firm's id, same tenant) | Job row created `FAILED`, `last_error=DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`; no fetch; foreign-firm context rejected (RLS + scoped lookup) |
| T10 | **Failed message — integrity** | Valid event, real document, **wrong `sha256`** | Fetch succeeds; computed hash ≠ expected → terminal `FAILED`, `last_error=SHA256_MISMATCH` (terminal, no retry loop) |
| T11 | **Producer retry/backoff (outbox)** | Stop broker → second upload (v2) → outbox row claimed, send fails → RETRY w/ backoff; start broker → drains to SENT; consumer processes v2 | `outbox_events` row: RETRY (retry_count increments, `next_attempt_at` backoff) while down; **SENT** after restart; consumer → new job PROCESSED (v2 sha verified) |

**Not covered (out of Phase 2 scope / by design):** OCR extraction results (flag off → `extraction_results` stays empty; T3/T4 verify 0 rows as expected), metadata/classification/review-queue/auto-filing, multi-partition ordering (topic has 1 partition), cross-tenant Kafka ACLs (no broker auth in dev P1).

**Known deviations reported honestly:** F-1 (stray flag-OFF poller deferred one v2 outbox cycle — recovered, no loss) and F-4 (T6b label `parse_failed` vs `missing_required_keys`). Neither blocks PASS.
