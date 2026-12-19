# PHASE 2 — Kafka & Document-Capture Connectivity Report

**Run:** 2026-12-08 15:17–15:50 (+05:30) · broker = P1 `nexora-p1-kafka` @ `localhost:9094` (real, KRaft 4.3.2) — **not** embedded Kafka. Full evidence: `PHASE_2_TEST_EXECUTION_REPORT.md`.

## 1. Connectivity matrix

| Requirement (task §5) | Evidence | Status |
|---|---|---|
| **Broker connection** — real broker reachable by producer + consumer | core-app `core-app-producer-1` instantiated, cluster ID `5L6g3nShT-eMCtK--X86sw`; 3 capture-service consumer clientIds assigned partitions on 9094 | ✅ PASS |
| **Topic availability** | `nexora.documents.captured` present (1 partition, RF=1); DLQ topic auto-created on first dead-letter | ✅ PASS |
| **Producer** — upload → event → outbox → Kafka → delivery | API 201 CAPTURED → outbox `SENT` (15:31:29) → wire record offset 6, key `f88d1560-…`, full contract payload (independent `kafka-clients` read) | ✅ PASS |
| **Payload validation** | all contract fields present & consistent: `eventId`(=key=job event_id), `eventType=DOCUMENT_CAPTURED`, `tenantId`, `firmId`, `documentId`, `clientFileId`, `sha256`, `occurredAt`, `storageKey` (tenant-scoped path), `contentType`; `fileSize` null (F-2 — integrity is sha-based) | ✅ PASS |
| **Consumer** — connect/subscribe/receive/validate | group `capture-service` subscribed, assigned `captured-0`, auto-offset-reset earliest; event received 15:31:30 | ✅ PASS |
| **Tenant/firm context** | job ran under `TenantContext.set(tenant,firm)`; ownership re-derived server-side — T9 forged firm → terminal `DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`; no cross-tenant read ever succeeded | ✅ PASS |
| **Dedupe** | T5 exact replay → UNIQUE(tenant,event) → Duplicate → skip; still 1 job row; group lag 0 | ✅ PASS |
| **Create jobs / persist status** | 1 valid event = 1 `document_processing_jobs` row: QUEUED→PROCESSING→PROCESSED with `verified_sha256` (fetched-bytes hash) | ✅ PASS |
| **Retries** | outbox RETRY ×3 w/ exponential backoff while broker down → SENT after restart (T11); consumer requeue path (`requeueForRetry` + 15 s `CaptureJobDrainRunner` drain claim) audited; no live transient-storage failure forced | ✅ PASS* |
| **Consumer restart** | service stopped/started → re-subscribe, resume from committed offset → post-restart event PROCESSED (T8) | ✅ PASS |
| **Broker restart** | stop → producer `TimeoutException` (loud); start → re-produce + consume (T7) | ✅ PASS |
| **Invalid event** | 3 malformed/invalid records → DLQ `nexora.documents.dlq` (3 records), reasons `parse_failed`×2, `missing_required_keys`×1; main group commits past them (T6) | ✅ PASS |
| **Failed message** | integrity: T10 `SHA256_MISMATCH` terminal FAILED; ownership: T9 terminal FAILED. Both persisted as terminal job rows (no retry loop) | ✅ PASS |

\* consumer-side auto-requeue on a **transient storage** failure was not forced live (forcing a Wasabi outage in the shared env was out of scope); the requeue + drain path was verified by code audit and its unit/integration suites (217 capture-service tests green at `ea680e0`), and its outbox analogue (T11) was proven live. Reported honestly as partial-live.

## 2. End-to-end path (frontend → … → job)

The §6 E2E path **Frontend → Core App → PostgreSQL Outbox → Kafka → Capture Service → Processing Job** was verified with real API + DB + log + wire evidence at every hop:

```
Upload (POST /api/v1/client-files/{cf}/upload)  [HTTP 201, captureStatus=CAPTURED]
  └─ Wasabi PUT + document_captures=CAPTURED + outbox insert (one tx)      [DB: outbox_events PENDING→SENT]
     └─ OutboxDispatcher 10 s poll → claim_outbox_events → KafkaTemplate.send   [core.log 15:31:28]
        └─ nexora.documents.captured offset 6, key f88d1560-…              [independent wire read]
           └─ capture-service @KafkaListener (group capture-service)       [capture.log 15:31:30]
              └─ Wasabi fetch + firm-ownership + sha256 cross-check
                 └─ document_processing_jobs f88d1560-… = PROCESSED (verified_sha256 = a989d557…)
```

**Verdict: E2E PASS on the real stack.** (The frontend hop was intentionally not driven — same API the frontend calls; the requirement is the service-level chain, and "real API responses, DB records, logs" were all captured.)

## 3. Residual connectivity notes

1. **No broker auth in dev P1** — ACLs/tenant-isolation at the broker level is not exercised (dev posture). Tenant isolation is enforced in-app (RLS + scoped lookups + event-ownership re-validation), proven by T9/T10.
2. **Single-partition topic** — ordering tests are per-occurrence (key=eventId) only; partition-count scaling not in scope.
3. **Async send nuance (F-3, pre-existing):** accepted sends whose futures fail are not re-tried; the outbox RETRY path covers synchronous send failures (demonstrated in T11).
4. **Stray dispatcher (F-1):** an older core-app instance polling with the flag off briefly deferred the v2 row; flag-ON instances recovered it — no loss. See TODO.
5. **Topic smoke residue:** P1 topic holds this run's test records (retention default); DLQ holds 3 intentional test payloads. Cleanup → `PHASE_2_TODO.md`.
