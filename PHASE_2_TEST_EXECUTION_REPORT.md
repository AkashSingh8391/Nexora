# PHASE 2 — Kafka & Document-Capture Connectivity: Test Execution Report

**Run:** 2026-12-08 15:17–15:50 (+05:30) · **Branch:** `sprint_4` @ `ea680e0` · **All evidence real — no fabricated results.**

## Run environment

| Component | Instance | Notes |
|---|---|---|
| Kafka broker | P1 container `nexora-p1-kafka` @ `localhost:9094` (apache/kafka:4.3.2 KRaft) | started for this run; restarted in T7 |
| PG | team shared `…:5432/nexora` (PostgreSQL 18.7) | read-only evidence queries via JDBC helper (values never printed) |
| Redis / Wasabi | team endpoints from `.env` | no secrets in this report |
| identity-service | `:8082` (PID 23980), profile dev | health 200 |
| core-app | `:8080` (PID 27756), `HAAKWS_OUTBOX_KAFKA_ENABLED=true`, `KAFKA_BROKERS=localhost:9094` | health 200 |
| capture-service | `:8085` (PID 26108 → restarted 39772 for T8) | health 200 |
| Test tenant | `1e95d2e7-…6c52` ("P2 Kafka Capture b3e9", firm `8e74874c-…`) | created fresh via public API; admin activated via email-code flow |
| Test document | `b5c3ddc8-…` (v1, 118 B, sha `a989d557…`) / v2 `db94fa52-…` (90 B, sha `c58822c8…`) | stored in Wasabi, tenant-scoped storage key |

## Result summary

| # | Case | Result | Evidence pointer |
|---|---|---|---|
| T1 | Broker connection | **PASS** | producer/consumer bind lines below |
| T2 | Topic availability | **PASS** | topic list |
| T3 | Producer → outbox → Kafka → delivery | **PASS** | API 201 + outbox SENT + wire offset 6 |
| T4 | Consumer connect/subscribe/receive/validate/jobs | **PASS** | log "PROCESSED" + job row |
| T5 | Duplicate handling | **PASS** | replay offset 15, still 1 job row, group @16/16 |
| T6 | Invalid event → DLQ | **PASS** | 3 DLQ records; reasons logged |
| T7 | Broker restart | **PASS** | TimeoutException while down; re-produce + consume after |
| T8 | Consumer restart | **PASS** | re-subscribe; post-restart job PROCESSED |
| T9 | Forged ownership → terminal fail | **PASS** | `FAILED / DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM` |
| T10 | sha mismatch → terminal fail | **PASS** | `FAILED / SHA256_MISMATCH` (expected vs got logged) |
| T11 | Producer retry/backoff (outbox) | **PASS** | RETRY ×3 w/ backoff while down; SENT 15:49:32; v2 job PROCESSED |

**11/11 PASS. No failed tests. No blocked tests.** Deviations: F-1 (stray flag-OFF poller, recovered) + F-4 (DLQ reason label) — reported in `PHASE_2_TEST_CASES.md`.

## T1 — Broker connection (real)

- core-app producer init: `core.log` 15:31:28 — `[Producer clientId=core-app-producer-1] Instantiated an idempotent producer` + `Cluster ID: 5L6g3nShT-eMCtK--X86sw` (Kafka 4.2.2 client, broker KRaft).
- capture-service consumers: `capture.log` 15:17:31–32 — three `ClassicKafkaConsumer`s (groups `capture-service`, `capture-classification`, `capture-confidence`) subscribed; "partitions assigned" for `nexora.documents.captured-0`, `…ocr-completed-0`, `…classified-0`.
- `kafka-broker-api-versions.sh --bootstrap-server localhost:9094` answered after each broker start (used as T7's readiness gate).

## T2 — Topic availability (real)

`kafka-topics.sh --list` on P1 → `nexora.documents.captured` present, **1 partition, RF=1**. (`…ocr-completed`, `…classified` also present; `…dlq` absent until first DLQ publish — created lazily, observed.)

## T3 — Producer connectivity: upload → outbox → Kafka → delivery (real)

API chain (all HTTP 200/201/204 against live services):
1. `POST /api/v1/auth/register` → firm `8e74874c-…`, admin PENDING.
2. `POST /api/v1/auth/login` → token (483 chars; PENDING login allowed by design; core-app status gate required activation next).
3. Activation: `POST /api/v1/auth/email-code` → code read from team Redis key `otp:email:<sha256(email)>` via RESP helper → `POST /api/v1/auth/verify-email` → `{"status":"ACTIVE","emailVerified":"true"}`.
4. `POST /api/v1/clients` → client `64331f50-…` (+ auto client-file).
5. `POST /api/v1/client-files` → matter `c35f96b8-…`.
6. `POST /api/v1/client-files/c35f96b8-…/upload` (multipart, 118 B PDF):

```
HTTP 201
{"documentId":"b5c3ddc8-…","clientFileId":"c35f96b8-…","originalName":"p2cap.pdf",
 "sha256":"a989d557…","storageBackend":"wasabi","version":1,"captureStatus":"CAPTURED"}
```

Chain evidence:
- `outbox_events` row: `id 4e812f3e-…`, `event_type=document.captured`, `aggregate_id=b5c3ddc8-…`, **status=SENT, published=t, published_at 15:31:29**, retry_count 0.
- `core.log` 15:31:28 `OutboxDispatcher`: "outbox: document capture event 4e812f3e-… published to nexora.documents.captured (document b5c3ddc8-…)".
- **Independent wire read** (`KafkaRead`, raw kafka-clients against the broker): partition 0, **offset 6, key `f88d1560-…`** (= stable event id) with full payload:

```json
{"eventId":"f88d1560-…","eventType":"DOCUMENT_CAPTURED","tenantId":"1e95d2e7-…","firmId":"8e74874c-…",
 "documentId":"b5c3ddc8-…","clientFileId":"c35f96b8-…","sha256":"a989d557…",
 "occurredAt":1796724083.9785388,
 "storageKey":"1e95d2e7-…/8e74874c-…/c35f96b8-…/b5c3ddc8-…-p2cap.pdf",
 "contentType":"application/pdf","fileSize":null,"capturedAt":1796724083.9785388}
```

**Payload validation:** every contract field present; `eventId` = record key = later `document_processing_jobs.event_id`; tenant/firm come from server-side JWT-verified claims (outbox payload), not client input; `fileSize` null (F-2, integrity is sha-based). `document_captures` row: **CAPTURED** (registered 15:31:24, captured 15:31:25).

## T4 — Consumer connectivity: receive/validate/tenant-firm/dedupe/jobs/retries (real)

- `capture.log` 15:31:30: `DocumentCaptureProcessingService: capture: f88d1560-… PROCESSED (118 bytes, sha256=a989d557…)` — Wasabi fetch succeeded, ownership verified (firm-scoped `findDocument`), fetched-bytes hash == event sha.
- `document_processing_jobs`: `event_id=f88d1560-…`, **status=PROCESSED**, retries 0, `verified_sha256=a989d557…`, enqueued 15:31:23 → started 15:31:30 → finished 15:31:31 (one claim, one processing pass).
- `extraction_results`: **0 rows** for the tenant — expected, OCR publish flag OFF (out of scope; pipeline's OCR step Skipped).
- Retry path (requeueForRetry + `CaptureJobDrainRunner` 15 s drain) verified by code audit + T11's outbox analogue; no live retryable storage failure was forced (T10 used the terminal integrity path instead).

## T5 — Duplicate event handling (real)

- Republished the **exact** T3 record (key `f88d1560-…`, same payload) → broker offset **15**.
- Consumer group `capture-service` committed **16/16** (consumed the replay) with `Lag 0`.
- `document_processing_jobs` for the tenant: **still exactly one row** for `f88d1560-…` (PROCESSED, retries 0) — `insertIfAbsent` hit UNIQUE(tenant,event) → `AcceptOutcome.Duplicate` → skip (log at DEBUG: "capture: duplicate event … skipped"). No second Wasabi fetch, no second job.

## T6 — Invalid events → DLQ (real)

Produced three bad records (offsets 16–18):

| offset | record | consumer log (15:38:00–49) | DLQ |
|---|---|---|---|
| 16 | `this is not json at all` | WARN `malformed payload (…offset=16 reason=parse_failed) — dead-lettering; excerpt: this is not json at all` | row 0 |
| 17 | `{"eventType":"DOCUMENT_CAPTURED"}` | WARN `offset=17 reason=parse_failed` (F-4: missing non-nullable keys throw in Jackson) | row 1 |
| 18 | blank `eventId/tenantId/firmId/documentId` | WARN `offset=18 reason=missing_required_keys` | row 2 |

- `nexora.documents.dlq` auto-created (1 partition, RF=1); **end offset = 3**; DLQ contents (keyed by source topic `nexora.documents.captured`): `this is not json at all` / `{"eventType":"DOCUMENT_CAPTURED"}` / blank-keys payload — the original values preserved for re-drive.
- Main group committed **18/18**, Lag 0 — malformed records dead-lettered, not looped.
- Broker-log note: first DLQ publish logged `UNKNOWN_TOPIC_OR_PARTITION` recoverable metadata refresh (topic just created) — self-healed; all 3 records present.

## T7 — Broker restart (real)

- `docker stop nexora-p1-kafka` → publish attempt: `TimeoutException: Topic nexora.documents.captured not present in metadata after 60000 ms` (**loud failure, no silent loss**).
- `docker start` + readiness gate (`kafka-broker-api-versions` OK) → produced `p2-t7-afterrestart` (offset 22) → consumer (still running, auto-reconnected) log 15:42:03: `capture: p2-t7-afterrestart PROCESSED (118 bytes, sha256=a989d557…)` → job row PROCESSED.

## T8 — Consumer restart (real)

- Stopped capture-service JVM (26108), relaunched (39772): log 15:40:06 re-subscribes all three groups; consumer resumes from committed offsets (`Setting offset … to the committed offset`).
- Produced `p2-t8-restart` (offset 21) after restart → log 15:40:37 `capture: p2-t8-restart PROCESSED (118 bytes, sha256=a989d557…)` → job row PROCESSED.

## T9 — Tenant/firm context: forged ownership (real)

- Event `p2-t9-forged-firm`: tenant P2, **`firmId` = a different firm's id** (`511d555c-…`, Nexora Test Firm's), document = P2's `b5c3ddc8`.
- Consumer 15:39:18: `WARN capture: p2-t9-forged-firm terminal — document b5c3ddc8-… not found / not owned by firm 511d555c-…` → job row **FAILED**, `last_error=DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`, retries 0. Ownership gate holds (scoped lookup + RLS); event ownership was **not** trusted.

## T10 — Failed message: integrity (real)

- Event `p2-t10-sha-mismatch`: real P2 document, `sha256=deadbeef×8` (wrong).
- Consumer 15:39:22: `ERROR capture: p2-t10-sha-mismatch terminal — sha256 mismatch (expected deadbeef…, got a989d557…)` → job row **FAILED**, `last_error=SHA256_MISMATCH`. Terminal (a mismatch of the recorded hash never self-heals — no retry loop).

## T11 — Producer retry/backoff via outbox (real)

- Second upload (v2, 90 B, sha `c58822c8…`) **while the broker was stopped** (T7 window):
  - API still 201 `CAPTURED` (the CAPTURED flip + outbox insert is local + PG — Kafka delivery is decoupled, exactly the point of the outbox pattern).
  - `core.log` 15:43:57: `WARN outbox: kafka send for capture event 6504e087-… failed: Send failed`; outbox row `db94fa52-…` → **status=RETRY**, `retry_count=1`, `next_attempt_at` backoff (30 s base ×2^n, cap 3600 s).
  - **Deviation F-1 observed:** one intermediate poll (by a stray flag-OFF dispatcher instance — see F-1) finished the row `PENDING` with `last_error="kafka outbox disabled; deferred"`; a subsequent flag-ON poll claimed it again (the row was back in claimable PENDING state) and progressed RETRY → … → **SENT** after `docker start` (15:49:32, retry_count 3, `published_at` set).
  - Consumer processed the v2 event: `document_processing_jobs` row `34af91fd-…` **PROCESSED**, `verified_sha256=c58822c8…` (v2's hash — a fresh job, not the v1 one).

## Final state (post-run)

- Consumer group `capture-service` on `nexora.documents.captured`: **24/24, lag 0** (includes all T3/T5–T11 events).
- P2 tenant `document_processing_jobs` (6 rows): `f88d1560` PROCESSED · `p2-t9-forged-firm` FAILED (ownership) · `p2-t10-sha-mismatch` FAILED (integrity) · `p2-t8-restart` PROCESSED · `p2-t7-afterrestart` PROCESSED · `34af91fd` (v2) PROCESSED.
- P2 tenant `outbox_events`: both rows **SENT**. `nexora.documents.dlq`: 3 records (intentional test payloads).
- Test artifacts left: P2 tenant + matter + 2 Wasabi objects (P2 storage-key prefix `1e95d2e7-…`), DLQ test records, and stray records in the captured topic. All disposable dev data in the shared dev stack — cleanup is a PHASE_2_TODO item, deliberately not auto-executed (shared-DB rule).
