# PHASE 2 — TODO / Follow-ups

Carried from the audit, execution, and connectivity runs (2026-12-08, branch `sprint_4` @ `ea680e0`). Phase 2 itself is **PASS**; the items below are hardening, observability, and cleanup — none are Phase-2 blockers.

## Correctness / hardening

- [ ] **F-1 — Identify & stop stray flag-OFF core-app dispatchers.** During the broker-down window a poller running with `HAAKWS_OUTBOX_KAFKA_ENABLED` unset/`false` deferred the live v2 outbox row (`PENDING`, `last_error="kafka outbox disabled; deferred"`), delaying its delivery until a flag-ON poller reclaimed it. No loss, but it shows a single outbox table shared by multiple dispatchers with *different flag states* is fragile. Actions: (a) confirm only one core-app instance polls the outbox in this env; (b) add a **log line on the PENDING-defer finish** in `OutboxDispatcher.dispatchDocumentCaptured` (today it's silent — that's how it hid); (c) consider a startup log of the resolved `nexora.outbox.kafka-enabled` value so flag state is auditable.
- [ ] **F-3 — Harden async Kafka send.** `KafkaTemplate.send` returns a `CompletableFuture`; the outbox RETRY path (and the OCR publisher) catch only **synchronous** failures. Add `.whenComplete` → mark RETRY (outbox) so an already-accepted-but-failed delivery re-drives instead of staying SENT. Pre-existing nuance (documented in P0 report §8); out of Phase-2 scope.
- [ ] **Consumer transient-storage retry (live).** The requeue + `CaptureJobDrainRunner` path is code-audited and unit/integration-covered, but a *live* Wasabi transient failure was not forced. Add a controlled test (e.g. an unreachable storage key) to drive `STORAGE_FETCH_FAILED` → `requeueForRetry` → drain re-drive to PROCESSED, closing the "Retries" requirement at full live coverage.

## Contract / observability

- [ ] **F-2 — Decide `fileSize` on the wire.** Producer currently emits `fileSize=null` (consumer doesn't need it — integrity is sha-based). Either populate it from `files.size_bytes` in `OutboxDispatcher.dispatchDocumentCaptured`, or drop the optional field to avoid a perpetually-null contract member. Low risk; coordinate with any downstream consumer of the shared DTO.
- [ ] **`document_captures.consumed_at` stays null.** After successful processing the registry's `consumed_at` is not stamped by the capture path observed this run (job rows carry the truth). Confirm whether a consumer callback is expected to stamp it, or mark it as informational-only. (Do not change V28 document-lifecycle statuses per the standing rule.)
- [ ] **DLQ reason label (F-4).** Valid-JSON-but-missing-keys reports `parse_failed` (Jackson) rather than `missing_required_keys` (blank-key branch). Optional: pre-check required-key presence before Jackson so the DLQ counter tag is precise. Cosmetic; behaviour (dead-letter) is already correct.

## Config hygiene

- [ ] **Redis port divergence.** `.env` points at team Redis `:6379` (password); P1 compose Redis is on `:6381`. Booting services with a `REDIS_PORT` override against the *remote* host caused all services to 503 in this run. Document the correct pairing in the P1 runbook and/or add a startup check that health-checks the intended Redis endpoint.
- [ ] **Default-on vs explicit flags.** `HAAKWS_OUTBOX_KAFKA_ENABLED` and `CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED` default **OFF** (by design, safe). If the dev P1 stack should run with capture flow live, either (a) set `HAAKWS_OUTBOX_KAFKA_ENABLED=true` in the P1 compose for core-app, or (b) keep it explicit-per-run. Do **not** flip `CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED` until the OCR/metadata/classification chain is in scope. Confirm the intended posture with the team.

## Cleanup (shared-DB / shared-store rule — do only with approval)

- [ ] **P2 test tenant data** (dev, disposable): tenant `1e95d2e7-5ac9-4c91-8e06-50a5d88f6c52` — firm, user, client, matter, 2 files, 2 capture rows, 6 processing-job rows, 2 outbox rows, + 2 Wasabi objects under storage-key prefix `1e95d2e7-…`. Leave in place unless cleanup is requested (mirrors the rule-15 approval pattern).
- [ ] **Kafka test residue:** `nexora.documents.dlq` holds 3 intentional malformed payloads; `nexora.documents.captured` holds this run's records (default retention reaps them). Optionally reset the `capture-service` consumer group offset or consume-through so a fresh run starts clean.

## Deferred / out-of-scope (explicitly NOT in Phase 2)

- OCR extraction results, metadata extraction, classification, review-queue, auto-filing — do **not** build these now.
- identity-service changes — out of scope.
- Multi-account / cross-Region / CloudFormation — not applicable here.
