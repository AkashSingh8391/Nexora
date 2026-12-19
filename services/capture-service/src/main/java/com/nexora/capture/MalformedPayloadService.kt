package com.nexora.capture

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service

/**
 * Malformed Kafka payloads are NEVER dropped silently. One shared handler
 * for every consumer in this service:
 *
 *  1. **Count** — the `nexora.kafka.malformed.payload` counter (tags: topic,
 *     reason), exposed on the actuator/Prometheus endpoint the service
 *     already ships.
 *  2. **Log** — one WARN with the exact wire coordinates (topic, partition,
 *     offset) plus a bounded payload excerpt. The offset is the stable
 *     identifier of the undeliverable message: re-consume from that offset
 *     (or read the DLQ) to investigate or re-drive.
 *  3. **Dead-letter** — forward the undeliverable record to
 *     [DLQ_TOPIC] (a sibling of the event topics, so nothing leaves the
 *     broker and no new data path is invented) unless
 *     `nexora.capture.dlq-enabled` is false. The source partition is
 *     preserved as the DLQ partition (Kafka's own
 *     DeadLetterPublishingConsumerRetryPolicy convention: one DLQ
 *     partition per source partition), so a DLQ consumer re-drives in
 *     per-partition order.
 *
 * The forward is soft-fail: if the broker is unreachable there is nowhere
 * to send — the counter + log line (which carry topic/partition/offset)
 * are the durable record, and the handler does not throw: throwing would
 * only re-drive this SAME undeliverable record through the listener's
 * error path (infinite churn).
 *
 * Security: only a bounded EXCERPT of the payload is logged — never the
 * full body (extracted client text must not land in application logs).
 */
@Service
class MalformedPayloadService(
    private val kafkaTemplate: KafkaTemplate<String, String>,
    registryProvider: ObjectProvider<MeterRegistry>
) {
    private val log = LoggerFactory.getLogger(MalformedPayloadService::class.java)

    companion object {
        /** The dead-letter topic every malformed record in this service lands on. */
        const val DLQ_TOPIC = "nexora.documents.dlq"
        private const val EXCERPT_CHARS = 256
    }

    /** Coarse classification of WHY a payload was rejected — the counter tag. */
    enum class Reason {
        /** Not even valid JSON / not the expected shape. */
        PARSE_FAILED,
        /** Valid JSON of the event shape, but a required key is missing/blank. */
        MISSING_REQUIRED_KEYS;

        fun tag(): String = name.lowercase()
    }

    private val counter: Counter = registryProvider
        .orderedStream()
        .findFirst()
        .orElseGet { SimpleMeterRegistry() }
        .counter("nexora.kafka.malformed.payload")

    /**
     * Handle one undeliverable record: count, log the exact coordinates,
     * dead-letter it. `reason` is the coarse classification that tags the
     * counter. Never throws.
     */
    fun handle(
        topic: String,
        partition: Int?,
        offset: Long?,
        payload: String,
        reason: Reason,
        dlqEnabled: Boolean
    ) {
        counter.increment()
        log.warn(
            "kafka: malformed payload (topic={} partition={} offset={} reason={}) — dead-lettering; excerpt: {}",
            topic, partition, offset, reason.tag(), payload.take(EXCERPT_CHARS).replace('\n', ' ')
        )
        if (!dlqEnabled) return
        try {
            // Key = source topic; partition = source partition: per-topic,
            // per-partition ordering inside the DLQ. A null partition (header
            // absent) just lets the broker pick — still a valid forward.
            if (partition != null) {
                kafkaTemplate.send(DLQ_TOPIC, partition, topic, payload)
            } else {
                kafkaTemplate.send(DLQ_TOPIC, topic, payload)
            }
        } catch (e: Exception) {
            // No broker ⇒ nothing to forward; the metric + log line above
            // are the record. Do NOT throw (see class doc).
            log.error(
                "kafka: DLQ forward failed (topic={} partition={} offset={} reason={}) — " +
                    "the record was NOT dead-lettered; recover from the offset",
                topic, partition, offset, reason.tag(), e
            )
        }
    }
}
