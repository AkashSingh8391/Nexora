package com.haawks.core.email

import com.fasterxml.jackson.databind.ObjectMapper
import com.haawks.shared.event.DocumentCapturedEvent
import org.slf4j.LoggerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock

/**
 * Async outbox dispatcher — the delivery half of the outbox pattern.
 *
 * A single [ReentrantLock] makes one poll-at-a-time within this JVM, and the
 * DB claim is atomic across JVMs (row locks + READ COMMITTED re-check), so a
 * multi-node deployment still dispatches each event once. Each poll:
 *
 *   1. [OutboxEventStore.claimBatch] claims PENDING/RETRY (or stale) events.
 *   2. For each: parse payload, send via [EmailService] (SMTP) or — P0-1,
 *      for `document.captured` — publish the shared [DocumentCapturedEvent]
 *      to Kafka, then [OutboxEventStore.finish] to the outcome status:
 *        - provider disabled  → back to PENDING (re-tried once enabled)
 *        - unknown/bad event  → SKIPPED (terminal, never retried)
 *        - delivered          → SENT
 *        - permanent failure  → FAILED (last_error kept for investigation)
 *        - transient failure  → RETRY with exponential backoff next_attempt_at;
 *                               FAILED once [props]' maxRetries is exhausted
 *
 * The claimed-at stamp is passed to finish so a crashed dispatcher's late
 * write cannot clobber a re-claimed row.
 *
 * P0-1 (Kafka half): reuses this SAME dispatcher instead of a second
 * poller — the claim/finish state machine, backoff and stale-reclaim are
 * shared. `document.captured` rows publish to `haawks.documents.captured`
 * via the auto-configured [KafkaTemplate] (String key = the stable
 * eventId; value = the shared event JSON). A send failure is RETRYABLE
 * (exponential backoff, then FAILED) — nothing is lost: the outbox row
 * is the durable record and the event is re-announced on the next
 * attempt. Because `send` accepts the record synchronously but delivers
 * it on the producer's I/O thread, the dispatcher awaits the delivery
 * future: the row is marked SENT only when delivery completes, and an
 * already-accepted-but-failed delivery lands on the SAME RETRY/FAILED
 * path. The payload is the producer's P0-1 field set, re-serialised to
 * the shared wire type; no client data is logged.
 */
@Component
class OutboxDispatcher(
    private val store: OutboxEventStore,
    private val emailService: EmailService,
    private val provider: EmailProvider,
    private val props: EmailProperties,
    private val objectMapper: ObjectMapper,
    private val kafkaTemplate: KafkaTemplate<String, String>
) {

    private val log = LoggerFactory.getLogger(OutboxDispatcher::class.java)
    private val lock = ReentrantLock()

    companion object {
        private const val BASE_BACKOFF_SEC = 30L
        private const val MAX_BACKOFF_SEC = 3600L
        private const val BACKOFF_FACTOR = 2L
    }

    // F-1: the resolved Kafka-outbox flag state is auditable at startup.
    // One outbox table shared by multiple dispatcher instances with
    // DIFFERENT flag states is how a stray flag-OFF poller silently deferred
    // a live capture row in the 2026-12-08 run (the PENDING-defer branch
    // was previously silent) — a boot log of the resolved value makes every
    // instance's posture visible in its own log from the start. An init
    // block (constructor) keeps the log at the very top of each instance's
    // boot sequence, with no lifecycle-annotation dependency.
    init {
        log.info(
            "outbox: resolved flags — kafka capture dispatch enabled={} (poll every {} ms, batch {}); " +
                "sibling instances with the opposite flag state will defer live capture rows",
            props.outbox.kafkaEnabled, props.outbox.pollMillis, props.outbox.batchSize
        )
    }

    /**
     * One dispatch poll. Public so tests can drive it directly without
     * waiting on the scheduler. No-ops when nothing is claimable.
     */
    @Scheduled(fixedDelayString = "\${haawks.outbox.poll-millis:10000}")
    fun poll() {
        if (!lock.tryLock()) return
        try {
            val events = store.claimBatch(props.outbox.batchSize)
            if (events.isEmpty()) return
            for (event in events) dispatch(event)
        } catch (e: Exception) {
            // A claim/finish DB failure must not take down the scheduler; the
            // events stay PROCESSING and are reclaimed after the stale window.
            log.error("Outbox dispatch poll failed", e)
        } finally {
            lock.unlock()
        }
    }

    private fun dispatch(event: OutboxEvent) {
        // P0-1: route by event type FIRST — the capture event has no SMTP
        // `to` recipient (it is a Kafka event), so it must not fall into
        // the missing-recipient skip below.
        if (event.eventType == OutboxEventStore.EVENT_TYPE_DOCUMENT_CAPTURED) {
            dispatchDocumentCaptured(event)
            return
        }

        val to = event.payload["to"] as? String
        if (to.isNullOrBlank()) {
            log.warn("Skipping outbox event {}: missing recipient", event.eventId)
            store.finish(event, OutboxStatus.SKIPPED, "missing recipient", null)
            return
        }

        when (event.eventType) {
            OutboxEventStore.EVENT_TYPE_TEAM_INVITATION ->
                dispatchInvitation(event, to)
            OutboxEventStore.EVENT_TYPE_TEMP_PASSWORD ->
                dispatchTemporaryPassword(event, to)
            else -> {
                log.warn("Skipping outbox event {}: unknown type {}", event.eventId, event.eventType)
                store.finish(event, OutboxStatus.SKIPPED, "unknown event type", null)
            }
        }
    }

    /**
     * P0-1: deliver a `document.captured` outbox row to Kafka
     * (`haawks.documents.captured`, group `capture-service` consumes it).
     *
     *  - Feature off ([EmailProperties.Outbox.kafkaEnabled] = false): defer
     *    back to PENDING (the email "provider disabled; deferred"
     *    convention) — the event accumulates and delivers once the broker
     *    is configured. Nothing is dropped.
     *  - The payload is re-serialised to the SHARED [DocumentCapturedEvent]
     *    (java-shared — the exact shape the capture-service consumer
     *    parses, including its P0-1 optional fields) and sent with key =
     *    the stable `eventId` (per-occurrence partition ordering).
     *  - Send failure: RETRY with the shared exponential backoff, FAILED on
     *    budget exhaustion — the durable outbox row is the recovery
     *    record, so a broker blip never loses the event downstream.
     *  - No event payload is logged (it carries capture-time document
     *    descriptors, not client data — but the rule is: ids only).
     */
    private fun dispatchDocumentCaptured(event: OutboxEvent) {
        if (!props.outbox.kafkaEnabled) {
            // F-1: a flag-OFF poller defers the row back to PENDING so the
            // event accumulates until a flag-ON dispatcher delivers it. The
            // finish also persists the reason in `last_error`, but THIS was
            // previously the only sign of a defer in the logs — a stray
            // flag-OFF instance silently delaying a live capture row. One
            // info line makes any poller's flag state auditable per poll.
            log.info(
                "outbox: capture event {} deferred — kafka outbox disabled on this instance " +
                    "(haawks.outbox.kafka-enabled=false); row returns to PENDING until a flag-ON dispatcher delivers it",
                event.eventId
            )
            store.finish(event, OutboxStatus.PENDING, "kafka outbox disabled; deferred", null)
            return
        }
        val out = DocumentCapturedEvent(
            eventId = event.payload["eventId"] as? String ?: event.eventId.toString(),
            eventType = (event.payload["eventType"] as? String) ?: "DOCUMENT_CAPTURED",
            tenantId = event.payload["tenantId"] as? String ?: event.tenantId.toString(),
            firmId = event.payload["firmId"] as? String ?: "",
            documentId = event.payload["documentId"] as? String ?: event.aggregateId.toString(),
            clientFileId = event.payload["clientFileId"] as? String,
            sha256 = event.payload["sha256"] as? String,
            occurredAt = parseInstant(event.payload["capturedAt"]),
            storageKey = event.payload["storageKey"] as? String,
            contentType = event.payload["contentType"] as? String,
            // F-2: the outbox payload JSONB round-trips small whole numbers
            // back as Int, so `as? Long` here yielded null on the wire even
            // though ClientFileService enqueues a real byte count. Read via
            // Number and widen — Long values (the enqueued type) pass through
            // unchanged; a missing key stays null as before.
            fileSize = (event.payload["fileSize"] as? Number)?.toLong(),
            capturedAt = parseInstant(event.payload["capturedAt"])
        )
        try {
            val value = objectMapper.writeValueAsString(out)
            // F-3: `send` accepts the record synchronously and delivers it on
            // the producer's I/O thread — a failure that lands AFTER the
            // accept was invisible to the old catch (the row was already
            // marked SENT). Await the delivery future: SUCCESS → SENT, a
            // failed delivery → the same RETRY / FAILED budget path below.
            kafkaTemplate.send(DocumentCapturedEvent.TOPIC, out.eventId, value)
                .whenComplete { _, failure ->
                    try {
                        if (failure == null) {
                            store.finish(event, OutboxStatus.SENT, null, null)
                            log.info(
                                "outbox: document capture event {} published to {} (document {})",
                                event.eventId, DocumentCapturedEvent.TOPIC, out.documentId
                            )
                        } else {
                            onKafkaSendFailure(event, failure)
                        }
                    } catch (t: Throwable) {
                        // A finish-DB failure inside this future cannot be
                        // retried from here; the row stays PROCESSING and the
                        // V15 stale-claim window (10 min) re-claims it. This
                        // catch is only so that failure is not silent.
                        log.error(
                            "outbox: async finish for capture event {} failed — the row stays PROCESSING " +
                                "until the stale-claim window re-claims it",
                            event.eventId, t
                        )
                    }
                }
        } catch (e: Exception) {
            // Synchronous rejection (bad partitioner/serializer, metadata
            // timeout, producer already closed). The async path covers the
            // rest; both funnel into the shared RETRY/FAILED budget.
            onKafkaSendFailure(event, e)
        }
    }

    /**
     * Shared RETRY/FAILED budget for capture-event sends — one for the
     * synchronous rejection from [kafkaTemplate.send], one (F-3) for an
     * already-accepted delivery that fails on the producer's I/O thread
     * (a `Throwable`, hence the widened parameter). The outbox row is the
     * durable record, so nothing is lost either way.
     */
    private fun onKafkaSendFailure(event: OutboxEvent, e: Throwable) {
        log.warn("outbox: kafka send for capture event {} failed: {}", event.eventId, e.message)
        if (event.retryCount + 1 >= props.email.maxRetries) {
            store.finish(event, OutboxStatus.FAILED, "kafka send failed: ${e.message?.take(200)}", null)
        } else {
            val next = backoffAt(event.retryCount + 1)
            store.finish(event, OutboxStatus.RETRY, "kafka send failed: ${e.message?.take(200)}", next)
        }
    }

    /** The payload's `capturedAt` (ISO-8601 from jackson's Instant serialisation). */
    private fun parseInstant(raw: Any?): Instant? = when (raw) {
        is Instant -> raw
        is String -> runCatching { Instant.parse(raw) }.getOrNull()
        is Number -> runCatching { Instant.ofEpochMilli(raw.toLong()) }.getOrNull()
        else -> null
    }

    private fun dispatchInvitation(event: OutboxEvent, to: String) {
        if (!provider.isEnabled()) {
            store.finish(event, OutboxStatus.PENDING, "provider disabled; deferred", null)
            return
        }
        val result = emailService.sendInvitation(
            to = to,
            staffName = event.payload["staffName"] as? String,
            firmName = event.payload["firmName"] as? String ?: "your firm",
            roleName = event.payload["roleName"] as? String ?: "Staff",
            appBaseUrl = event.payload["appBaseUrl"] as? String,
            invitationToken = event.payload["invitationToken"] as? String
        )
        finishResult(event, result)
    }

    private fun dispatchTemporaryPassword(event: OutboxEvent, to: String) {
        if (!provider.isEnabled()) {
            store.finish(event, OutboxStatus.PENDING, "provider disabled; deferred", null)
            return
        }
        val rawPassword = event.payload["temporaryPassword"] as? String
        if (rawPassword.isNullOrBlank()) {
            store.finish(event, OutboxStatus.SKIPPED, "missing temporaryPassword in payload", null)
            return
        }
        val result = emailService.sendTemporaryPassword(
            to = to,
            staffName = event.payload["staffName"] as? String,
            firmName = event.payload["firmName"] as? String ?: "your firm",
            roleName = event.payload["roleName"] as? String ?: "Staff",
            temporaryPassword = rawPassword,
            appBaseUrl = event.payload["appBaseUrl"] as? String
        )
        finishResult(event, result)
    }

    private fun finishResult(event: OutboxEvent, result: DeliveryResult) {
        when (result) {
            is DeliveryResult.Sent ->
                store.finish(event, OutboxStatus.SENT, null, null)
            is DeliveryResult.Failed ->
                if (result.permanent) {
                    log.error("Permanent email failure for event {}: {}", event.eventId, result.message)
                    store.finish(event, OutboxStatus.FAILED, result.message, null)
                } else if (event.retryCount + 1 >= props.email.maxRetries) {
                    log.error("Outbox event {} exhausted {} retries; marking FAILED: {}",
                        event.eventId, props.email.maxRetries, result.message)
                    store.finish(event, OutboxStatus.FAILED, result.message, null)
                } else {
                    val next = backoffAt(event.retryCount + 1)
                    store.finish(event, OutboxStatus.RETRY, result.message, next)
                }
        }
    }

    /** Exponential backoff: BASE * FACTOR^(n-1), capped. n is the retry number. */
    private fun backoffAt(retryNumber: Int): Instant {
        var sec = BASE_BACKOFF_SEC
        repeat((retryNumber - 1).coerceAtLeast(0)) {
            sec = minOf(sec * BACKOFF_FACTOR, MAX_BACKOFF_SEC)
        }
        return Instant.now().plusSeconds(sec)
    }
}
