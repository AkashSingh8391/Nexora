package com.nexora.capture

import com.nexora.capture.support.awaitCondition
import com.nexora.capture.support.TestData
import io.micrometer.core.instrument.MeterRegistry
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.kafka.test.EmbeddedKafkaBroker
import org.springframework.kafka.test.context.EmbeddedKafka
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Duration
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * "Do not silently drop malformed production events": a record that cannot
 * parse into the consumer's DTO is (a) counted
 * (`nexora.kafka.malformed.payload`), (b) logged with its exact wire
 * coordinates, and (c) forwarded to [MalformedPayloadService.DLQ_TOPIC] —
 * proven here on an embedded broker, exactly like the
 * smoke-plain-text contamination that motivated the change
 * (`Unrecognized token 'smoke'`).
 *
 * Embedded scope: a real in-process Kafka, NOT the P1 broker on :9094.
 */
@EmbeddedKafka(
    partitions = 1,
    topics = [TestData.TOPIC, TestData.OCR_TOPIC, MalformedPayloadService.DLQ_TOPIC],
    brokerProperties = ["log.message.timeout.ms=1000"]
)
@SpringBootTest(properties = [
    "spring.profiles.active=test",
    "spring.kafka.bootstrap-servers=\${spring.embedded.kafka.brokers}",
    "spring.kafka.listener.auto-startup=true",
    "spring.kafka.consumer.auto-offset-reset=earliest",
    // The default (dlqEnabled = true) is what this test exercises.
])
class MalformedPayloadDlqTest {

    @Autowired private lateinit var broker: EmbeddedKafkaBroker
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var meterRegistry: MeterRegistry

    private val producer: KafkaProducer<String, String> by lazy {
        KafkaProducer(
            Properties().apply {
                put("bootstrap.servers", broker.getBrokersAsString())
                put("key.serializer", StringSerializer::class.java.name)
                put("value.serializer", StringSerializer::class.java.name)
            }
        )
    }

    @BeforeEach
    fun setUp() {
        jdbc.update("DELETE FROM tenant_common.document_processing_jobs")
        jdbc.update("DELETE FROM tenant_common.document_metadata")
    }

    @AfterEach
    fun tearDown() {
        producer.close()
    }

    private fun malformedPayloadCounter(): Double =
        meterRegistry.get("nexora.kafka.malformed.payload").counter().count()

    /** All DLQ records for one source topic, from a fresh consumer group —
     *  `null` while none exist yet, so [awaitCondition] keeps polling. */
    private fun dlqRecordsFor(sourceTopic: String): List<Pair<String, String>>? {
        val configs = java.util.Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString())
            put(ConsumerConfig.GROUP_ID_CONFIG, "dlq-count-${System.nanoTime()}")
            put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false")
        }
        val consumer = KafkaConsumer<String, String>(configs)
        return try {
            consumer.subscribe(listOf(MalformedPayloadService.DLQ_TOPIC))
            val out = mutableListOf<Pair<String, String>>()
            for (rec in consumer.poll(Duration.ofSeconds(2))) {
                if (rec.key() == sourceTopic) out.add(rec.key() to rec.value())
            }
            out.ifEmpty { null }
        } finally {
            consumer.close()
        }
    }

    @Test
    fun `a plain-text record on the captured topic is dead-lettered, counted, and creates no job`() {
        // The exact shape of the production incident: a plain-text
        // `smoke-value` on a topic whose consumer expects JSON.
        producer.send(
            ProducerRecord(TestData.TOPIC, "poison-key", "smoke-value")
        ).get(10, TimeUnit.SECONDS)

        // The consumer passed the record (job table must stay empty)…
        Thread.sleep(1_000)
        val jobs = (jdbc.queryForMap(
            "SELECT COUNT(*) AS n FROM tenant_common.document_processing_jobs")["n"] as Number).toInt()
        assertEquals(0, jobs, "a malformed record must not create a job row")

        // …but it was NOT dropped: the record is on the DLQ, whole (source
        // topic as key ⇒ re-drivable in per-topic order). awaitCondition keeps
        // polling the fresh-consumer DLQ view until the record lands.
        val dlq = awaitCondition(30_000) { dlqRecordsFor(TestData.TOPIC) }
        val (key, value) = dlq.first()
        assertEquals(TestData.TOPIC, key)
        assertEquals("smoke-value", value, "the DLQ carries the ORIGINAL payload, undamaged")

        // …and it is observable: the counter moved.
        assertTrue(malformedPayloadCounter() >= 1.0, "nexora.kafka.malformed.payload must count the drop")
    }

    @Test
    fun `a malformed OCR_COMPLETED record is dead-lettered keyed by its source topic`() {
        producer.send(
            ProducerRecord(TestData.OCR_TOPIC, "poison-key", "not json at all")
        ).get(10, TimeUnit.SECONDS)

        val dlq = awaitCondition(30_000) { dlqRecordsFor(TestData.OCR_TOPIC) }
        assertEquals(TestData.OCR_TOPIC, dlq.first().first, "key = source topic keeps per-topic order")
        assertEquals("not json at all", dlq.first().second)
    }
}
