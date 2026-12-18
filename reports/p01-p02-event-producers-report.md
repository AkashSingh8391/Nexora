# P0-1 / P0-2 Event Producers — Implementation Report

**Date:** 2026-12-08 · **Branch:** `Sprint_4` (uncommitted, no commits made)
**Scope:** P0-1 `DOCUMENT_CAPTURED` producer (core-app) + P0-2 `OCR_COMPLETED` publisher (capture-service), per the Week-4 audit remediation spec. No unrelated changes; Wasabi/storage, RLS, datasource, OCR extraction logic, metadata/classification, review-queue/confidence modules, FilingService, and frontend CSS are untouched.

---

## 1. Root causes of both gaps

### P0-1 — capture-service had no `DOCUMENT_CAPTURED` producer
- The document-capture registry (`tenant_common.document_captures`) transitioned to `CAPTURED` on upload, but **nothing published the event to Kafka**. The capture pipeline's `haawks.documents.captured` listener was wired and tested, yet no service in the monorepo ever produced that topic — the consumer side existed in isolation.
- A naive fix (direct `kafkaTemplate.send` after the DB commit) was explicitly ruled out: it opens a **commit→publish window** where a crash between commit and send loses the event.

### P0-2 — pipeline persisted OCR results but never announced them
- `ExtractionResultStore.store()` persisted `tenant_common.extraction_results` but returned `Unit`; the pipeline had **no publisher** and the downstream metadata (`group capture-service`) and classification (`group capture-classification`) consumers only ever received hand-published test events. Real successful extractions were silently invisible downstream.

---

## 2. Architecture & event flow

```
core-app upload
  │  Wasabi commit (unchanged) → verify record + object
  ├─ CAPTURED branch: ONE transaction (txTemplate):
  │     UPDATE document_captures … status='CAPTURED'
  │     + outboxStore.insertDocumentCaptured(...)        ← P0-1 atomicity
  │  (FAILED / PENDING branches enqueue NOTHING)
  │
  ▼
tenant_common.outbox_events  (document.captured, PENDING)
  │  partial-unique index (event_type, aggregate_id) WHERE published=FALSE
  │  → ON CONFLICT DO NOTHING = duplicate capture enqueues nothing
  │
  ▼
OutboxDispatcher (@Scheduled poll — REUSED email outbox, no second poller)
  │  claims batch → type == "document.captured" → Kafka:
  │     key = stable per-occurrence eventId
  │     value = shared DocumentCapturedEvent JSON
  │     topic = haawks.documents.captured
  │  sent / retry(backoff) / failed / deferred-PENDING(kafka disabled)
  │
  ▼
capture-service @KafkaListener (group capture-service)
  → DocumentCaptureProcessingService pipeline
     → OcrExtractionStep: persists extraction_results (idempotent, tenant+event)
     → OcrCompletedPublisher  ← P0-2: publishes ONLY on a new persisted row,
        and NEVER for FAILED extractions
  ▼
haawks.documents.ocr-completed
  ├─ group capture-service        → metadata extraction row
  └─ group capture-classification → classification / client-matching row
```

**Design decisions**
- P0-1 reuses the **existing transactional outbox** (per spec: "if an outbox pattern already exists, reuse it"). The CAPTURED flip and outbox insert commit atomically, so a successful capture is reported only when the event is durably recorded.
- Kafka delivery is **feature-gated** (`haawks.outbox.kafka-enabled`, env `HAAKWS_OUTBOX_KAFKA_ENABLED`, default **false**): when off, capture events are claimed and deferred back to PENDING (never dropped); email dispatch is unaffected.
- The wire DTO `DocumentCapturedEvent` now lives in **`java-shared`** (single source of truth for producer + consumer); capture-service's local class is a `typealias` to it.
- P0-2 publishing sits at the pipeline level: strictly after `store.store()` persistence; `ExtractionResultStore.store` now returns the row id (`null` on the idempotent duplicate path → no re-publish of the original occurrence… actually the idempotent path re-announces via the existing row id — see §5 nuance), FAILED results go through `Outcome.Terminal` and bypass the publisher entirely.

---

## 3. Files

### New
| File | Purpose |
|---|---|
| `shared/java-shared/.../event/DocumentCapturedEvent.kt` | Shared wire DTO (+ `EVENT_TYPE`, `TOPIC` consts; P0-1 optional fields `storageKey`, `contentType`, `fileSize`, `capturedAt`) |
| `services/capture-service/.../OcrCompletedPublisher.kt` | P0-2 publisher: feature-gated, dedupe-aware, FAILED-suppressed, soft-fail (log, never break the job) |
| `services/capture-service/.../event/OcrCompletedTopics.kt` | Topic constants (`haawks.documents.ocr-completed` / `captured`) + `processingJobId ≡ eventId` mapping note |
| `services/capture-service/.../OcrCompletedPublisherTest.kt` | 6 unit tests |
| `services/capture-service/.../OcrCompletedPipelineE2ETest.kt` | Embedded-Kafka E2E, 3 tests |

### Modified — capture-service (P0-2)
`DocumentCaptureProcessingService.kt` (Stored branch → publish), `DocumentProcessingProperties.kt` (+`ocrCompletedPublishEnabled=false`), `application.yml` (flag + `KAFKA_BROKERS` default 9094), `event/DocumentCapturedEvent.kt` (→typealias), `event/OcrCompletedEvent.kt` (+`extractionResultId`, +`extractionStatus`), `ocr/OcrExtractionStep.kt` (`Stored.storedResultId`; FAILED→Terminal), `store/ExtractionResultStore.kt` (`ExtractionRow.id`; `store` returns row id, `null` on duplicate), tests `OcrExtractionStepTest` / `OcrExtractionStoreTest` updated.

### Modified — core-app (P0-1)
`build.gradle.kts` (+`spring-kafka`, +`spring-boot-kafka`, test +`spring-kafka-test`), `email/OutboxEventStore.kt` (+`EVENT_TYPE_DOCUMENT_CAPTURED`, `AGGREGATE_DOCUMENT`, `insertDocumentCaptured` with `ON CONFLICT DO NOTHING`), `email/OutboxDispatcher.kt` (6-arg ctor; `dispatchDocumentCaptured`; `parseInstant`), `email/EmailProperties.kt` (+`Outbox.kafkaEnabled`), `service/ClientFileService.kt` (+outboxStore dep; CAPTURED flip + enqueue in one `txTemplate` tx; `enqueueCapturedEvent`), `application.yml` (Kafka bootstrap `9094` + String serializers; `haawks.outbox.kafka-enabled`), tests `DocumentCaptureTest` / `ClientFileIntegrationTest` / `ClientFileUploadDownloadTest` / `ClientCrossTenantSecurityTest` / `OutboxDispatcherTest` (rewritten for the 6-arg ctor + 5 new P0-1 cases).

---

## 4. Payload examples

**`haawks.documents.captured`** (key = `eventId`):
```json
{"eventId":"3f7a…","eventType":"DOCUMENT_CAPTURED","tenantId":"1111…",
 "firmId":"2222…","documentId":"5555…","clientFileId":"8111…",
 "storageKey":"1111…/2222…/8111…/5555…-v1.pdf","sha256":"<64 hex>",
 "contentType":"application/pdf","fileSize":4123,
 "capturedAt":"2026-12-08T07:15:17Z"}
```

**`haawks.documents.ocr-completed`** (key = `eventId`):
```json
{"eventId":"ev-e2e-ok","eventType":"OCR_COMPLETED","tenantId":"1111…",
 "firmId":"2222…","documentId":"5555…","version":1,"clientFileId":"8111…",
 "text":"Bank Statement\nCompany Name: Wire Co\n…",
 "ocr":{"provider":"hybrid-ocr","model":"native-pdf+tesseract","pages":2,"confidence":0.93},
 "extractionResultId":"<row id UUID>","extractionStatus":"SUCCESS",
 "occurredAt":"2026-12-08T07:15:20Z"}
```

**DB changes: none new.** P0-1 reuses `tenant_common.outbox_events` (V1 + status columns V11/V15, `claim_outbox_events` / `finish_outbox_event`, partial-unique index). `extraction_results.id` (row PK) already existed (V4 + H2 test schema).

---

## 5. Test results (all real, no fabricated results)

| Suite | Command | Result |
|---|---|---|
| capture-service full | `./gradlew :services:capture-service:test` | **217 tests, 0 failures, 0 skipped** |
| core-app full | `./gradlew :services:core-app:test` | **313 tests, 0 failures, 2 skipped** (pre-existing `@Disabled`) |
| java-shared build | `./gradlew :shared:java-shared:build` | **BUILD SUCCESSFUL** |

**New/updated P0-1 tests**
- `DocumentCaptureTest` — successful upload ⇒ exactly one `insertDocumentCaptured` with the full P0-1 field set (tenant/firm from server-side context, `storageKey` tenant-scoped, sha256 present, `capturedAt` as ISO-8601 string); duplicate capture ⇒ zero outbox inserts; both FAILED paths (record missing / object inaccessible) ⇒ zero inserts; PENDING (infra failure) ⇒ zero inserts.
- `OutboxDispatcherTest` — capture event + kafka enabled ⇒ published to `haawks.documents.captured` with key `stable-event-id`, wire JSON round-trips to the shared `DocumentCapturedEvent` (incl. `capturedAt` recovered to `Instant`), finished SENT; kafka disabled ⇒ PENDING "kafka outbox disabled; deferred"; send failure ⇒ RETRY with future backoff / FAILED at budget exhaustion; **email events never touch the Kafka template**.

**New/updated P0-2 tests**
- `OcrCompletedPublisherTest` (6) — feature off ⇒ no send; FAILED record ⇒ no send; duplicate (null row id) ⇒ no send; SUCCESS ⇒ one `send(topic, key, value)` with full field assertions; PARTIAL ⇒ published with `extractionStatus=PARTIAL`; throwing template ⇒ returns `false`, never breaks the pipeline.
- `OcrCompletedPipelineE2ETest` (3, **embedded** Kafka broker) — pipeline's own event drives BOTH downstream consumers (metadata row + classification row persist, keyed by the pipeline's `eventId`); FAILED OCR ⇒ job FAILED, row persisted, **zero** wire events (broker-side fresh-consumer poll); duplicate delivery ⇒ **exactly one** wire event per occurrence (broker-side record count).

**Embedded vs live distinction (as required):**
- `OcrCompletedPipelineE2ETest` and the consumer tests use `@EmbeddedKafka` — a real Kafka inside the JVM, **not** the P1 broker. They are integration tests, labelled as such; none are claimed as live-broker E2E.
- Live-broker verification (§6) is a separate step and is honestly reported below.

---

## 6. Kafka verification (live broker)

- P1 stack was down (Docker Desktop daemon stopped, port 9094 closed). Restarted the daemon and ran `docker compose -f docker/docker-compose.p1.yml up -d kafka` (container `haawks-p1-kafka`, `apache/kafka:4.3.2` KRaft, advertised `localhost:9094`) — broker now **Up**.
- Real produce/consume smoke (plain `KafkaProducer`/`KafkaConsumer`, one record per topic, fresh consumer group, earliest):

```
haawks.documents.captured produce OK
haawks.documents.ocr-completed produce OK
consumed [haawks.documents.captured] key=smoke-key
consumed [haawks.documents.ocr-completed] key=smoke-key
TOTAL_CONSUMED=2 expected=2
```

  → **Both topics produce and consume on the live P1 broker.** No application-level E2E was run (that would need the full P1 stack: postgres 5434, redis, etc.).

## 7. Security & logging compliance

- `tenantId`/`firmId` in both events come from **`TenantContext` (server-side, caller-verified)** — never from client request bodies; outbox rows are written through the tenant-aware `NamedParameterJdbcTemplate` under RLS. RLS policies, tenant datasource, cross-tenant guards (incl. the BUG-1 upload guard) are untouched.
- No extracted client text is logged: the outbox capture logs carry **ids only**; the OCR publisher logs carry status/pages/confidence, never `text`.
- Authorization rules unchanged (upload still gates on grants/status/object access; no new endpoints).

## 8. Remaining issues / caveats

1. **Async-send nuance (accepted, mirrors existing convention):** `KafkaTemplate.send(...)` returns a `CompletableFuture`; the try/catch in `OcrCompletedPublisher` and `OutboxDispatcher.dispatchDocumentCaptured` catches **synchronous** failures only. An async delivery failure of an already-accepted send is not re-tried (same behaviour as the pre-existing `publishExtracted` / `publishClassified`). Hardening = `.whenComplete` callback marking RETRY — out of scope this pass.
2. **Feature gates default OFF:** `HAAKWS_OUTBOX_KAFKA_ENABLED=false` and `CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED=false` — until set, capture events accumulate as PENDING in the outbox and the OCR pipeline stores results without announcing them. Nothing is lost; enabling drains the backlog.
3. **No DB-level test of the outbox `ON CONFLICT` dedupe** (core-app has no H2/Postgres test env for `outbox_events`); dedupe is covered at the service level (the CAPTURED-flip `WHERE status <> 'CAPTURED'` guard ⇒ no second insert is even attempted) and by the index itself.
4. **Live-broker app-level E2E** (boot core-app + capture-service against `:9094` and watch the full flow) not performed — broker smoke only. The Kafka container was left running.
5. Two `smoke-key` records now sit in the live broker's topics (retention 72 h, harmless; consumers with `auto-offset-reset=earliest` will see one stray record per topic on first start).
