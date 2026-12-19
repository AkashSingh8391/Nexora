# PHASE 2 — Kafka & Document-Capture Connectivity: Implementation Report

**Date:** 2026-12-08 · **Branch:** `sprint_4` (HEAD `ea680e0`) · **Scope:** verify + complete the Kafka-based document-capture workflow; resolve feature-flag config; run live broker connectivity + E2E; report.

**Headline: Phase 2 = PASS.** No code changes were required — the P0-1/P0-2 implementation (transactional outbox producer, capture-service consumer, dedupe, DLQ, retry, drain) was already complete and correct. This phase **audited** it, **resolved the two feature-flag config gaps by boot-time environment** (no `.env`/compose changes committed), and **proved the live chain end-to-end against the real P1 broker** with reproducible evidence. Findings below are observations, not fixes (fixes would require touching core-app/capture-service, which Phase 2 restricts unless justified — none were justified).

---

## 1. Audit — what exists (verified, not assumed)

| Piece | Location | State at audit |
|---|---|---|
| Producer (P0-1) | `core-app` `ClientFileService.upload` → `outboxStore.insertDocumentCaptured` in ONE tx | CAPTURED flip + outbox insert atomic; idempotent (`ON CONFLICT (event_type, aggregate_id) WHERE published=FALSE AND status NOT IN ('FAILED','SKIPPED') DO NOTHING`) |
| Outbox dispatch | `core-app` `OutboxDispatcher` (`@Scheduled` 10 s poll, V15 `claim_outbox_events`/`finish_outbox_event` SECURITY DEFINER) | PENDING → claim → Kafka → SENT; transient send fail → RETRY (exp. backoff 30 s ×2, cap 3600 s); flag off → PENDING "deferred"; max retries → FAILED |
| Wire DTO | `java-shared` `com.nexora.shared.event.DocumentCapturedEvent` | Single source of truth; consumer uses a typealias |
| Consumer | `capture-service` `DocumentCaptureProcessingService` `@KafkaListener(topics=["nexora.documents.captured"], groupId="capture-service")` | auto-offset-reset=earliest; parse → dedupe (`insertIfAbsent` UNIQUE(tenant,event)) → claim → Wasabi fetch → ownership cross-check → sha256 cross-check → PROCESSED / terminal FAILED / requeue |
| Malformed handling | `MalformedPayloadService` | count + WARN (topic/partition/offset + 256-char excerpt only) + dead-letter to `nexora.documents.dlq` (on by default; partition preserved) |
| Retry/drain | `ProcessingJobStore.requeueForRetry` + `CaptureJobDrainRunner` (`@Scheduled` 15 s, gated by `CAPTURE_DRAIN_ENABLED`) | terminal-vs-retryable split; stale-claim reclaim |
| Migrations | core-app V1/V11/V15 (outbox + claim/finish fns); capture-service V1–V8 (jobs + drain claim fn) | all applied to shared PG (flyway up-to-date at boot) |
| Broker/topics | P1 `nexora-p1-kafka` (apache/kafka:4.3.2 KRaft, `localhost:9094`) | topics `nexora.documents.captured` (1 partition, RF=1), `…ocr-completed`, `…classified`; DLQ topic auto-created on first DLQ publish |
| **Duplicate producers/consumers** | searched all services | **None.** Single producer path (`ClientFileService` is the only `insertDocumentCaptured` caller); single listener group on the captured topic |

## 2. Config issues found & resolved (as directed: "enable only after verifying connectivity")

1. **`HAAKWS_OUTBOX_KAFKA_ENABLED`** (default `false`) — with it off, capture events sit PENDING forever. **Resolution:** enabled **only for the core-app boot environment** (`HAAKWS_OUTBOX_KAFKA_ENABLED=true`, `KAFKA_BROKERS=localhost:9094`), *after* verifying the P1 broker was up and the topic existed (kafka-topics list + produce/consume smoke). No committed `.env`/compose change.
2. **`CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED`** (default `false`) — out of Phase 2 scope (OCR chain: extraction/metadata/classification). **Left OFF** per "do not blindly enable every flag".
3. **Redis divergence (caught live):** `.env` points at team Redis `201.18.201.83:6379` (password auth), while P1 compose Redis runs on `6381`. A boot that mixed the two → all services 503 (health DOWN). Fixed by booting services straight off `.env` (no port override). Documented in `PHASE_2_TODO.md`.
4. **Payload-field divergence vs task text:** the task lists `fileName`; the existing wire contract carries `storageKey`/`contentType`/`fileSize` (no `fileName`) — the consumer derives a display name from the `storageKey` tail. Per "follow the existing event contract", **no change made**; noted as observation F-2.

## 3. What was implemented in this phase

**No production code changes.** (The restriction "do not modify core-app unless required and explicitly justified" held throughout — the audit found the implementation complete and correct; every live test passed against it.) Work performed:

- Brought up identity (`:8082`), core-app (`:8080`, flag on), capture-service (`:8085`) against the P1 broker + team PG/Redis/Wasabi.
- Drove the real API path: register firm → activate (email-code flow) → create client → create matter (client file) → **multipart document upload** → observe the full chain.
- Ran the 11-case live connectivity battery (see `PHASE_2_TEST_CASES.md` / execution report) against the **real broker**, including consumer restart, broker restart, duplicate replay, malformed/DLQ, forged-ownership and sha-mismatch cases.
- Verified payload field-by-field against the wire, and DB state at every hop.

## 4. Findings (all honest; none block Phase 2 PASS)

- **F-1 · A flag-OFF dispatcher poller was observed deferring a live row.** During the broker-down window, one poll of the v2 outbox row finished it `PENDING` with `last_error="kafka outbox disabled; deferred"` — a string that only the flag-OFF branch writes. The flag-ON instance (PID 27756) recovered it on the next claim and delivered it (RETRY ×3 → SENT 15:49:32, consumer PROCESSED). Impact: one deferral cycle, **no loss, no duplicate delivery**. The deferral branch is **silent** (no log line), which is how it hid. Mitigations → `PHASE_2_TODO.md` (identify/stop stray core-app instances; add a log line on PENDING-defer finish).
- **F-2 · Contract vs task text:** no `fileName` field on `DocumentCapturedEvent`; `storageKey` carries it (consumer fallback at `DocumentCaptureProcessingService:173`). `fileSize` is serialised but the producer currently emits it `null` — harmless: the consumer re-verifies integrity by hashing the fetched Wasabi bytes against the event's `sha256`, not by size.
- **F-3 · Async-send nuance (pre-existing, accepted):** `KafkaTemplate.send` failures that surface only in the `CompletableFuture` callback are not retried (mirrors the existing `publishExtracted`/`publishClassified` convention). The outbox RETRY path covers the synchronous case demonstrated in T11. Hardening = `.whenComplete` → RETRY (out of scope; noted in P0 report §8 already).
- **F-4 · T6b classification nuance:** valid-JSON-but-missing-keys payloads report `reason=parse_failed` (Jackson non-nullable fields throw) rather than `missing_required_keys` (that branch fires only when keys are present but blank, T6c). Both are dead-lettered — behaviour is correct; only the label differs.

## 5. Security & isolation compliance (verified, not assumed)

- **No credentials exposed** in any report/log excerpt: DB/Redis/Wasabi access is via `.env` (never printed); the test identity used a throwaway local password which is not recorded in these documents.
- **Event ownership is NOT trusted:** the consumer ignores any client-supplied ownership and re-derives it — `findDocument(documentId, firmId)` scoped lookup (T9: forged `firmId` → terminal `DOCUMENT_NOT_FOUND_OR_NOT_OWNED_BY_FIRM`).
- **Integrity is re-verified:** fetched Wasabi bytes are sha256-hashed and cross-checked against the event (T10: wrong sha → terminal `SHA256_MISMATCH`).
- **Tenant/firm isolation:** every job runs under `TenantContext.set(tenant, firm)` with RLS-backed scoped SQL; the outbox claim/finish functions are `SECURITY DEFINER` scoped to `outbox_events` only (V11/V15 least-privilege grants to `nexora_app` + `nexora_migrator`, never PUBLIC).
- **Duplicate processing prevented:** outbox partial-unique index (one live row per document) + `document_processing_jobs` UNIQUE(tenant, event) + claim flip QUEUED→PROCESSING (T5: exact replay → 0 new jobs).
- **No extracted client text in logs:** capture-service logs ids/sha/status only; malformed handler logs a 256-char *excerpt* bounded by design (documented DLQ contract).

## 6. Verification environment

- Broker: P1 `nexora-p1-kafka` @ `localhost:9094` (KRaft 4.3.2). PG: team shared DB `…:5432/nexora` (PG 18.7). Redis/Wasabi: team endpoints from `.env`. Localstack/Clamav: P1 containers (untouched).
- All log/DB/wire evidence timestamps are local +05:30, 2026-12-08 15:17–15:50. Full per-test evidence: `PHASE_2_TEST_EXECUTION_REPORT.md`; connectivity matrix: `PHASE_2_CONNECTIVITY_REPORT.md`.
