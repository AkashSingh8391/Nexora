package com.haawks.capture

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.haawks.capture.config.ClientMatchingProperties
import com.haawks.capture.config.ClassificationProperties
import com.haawks.capture.config.ConfidenceProperties
import com.haawks.capture.config.DocumentProcessingProperties
import com.haawks.capture.config.OcrProperties
import com.haawks.capture.config.WasabiProperties
import com.haawks.capture.filing.FilingProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Document background-processing service (Sprint-4 capture/processing module).
 *
 * Boots as an independent worker, separate from the main Haawks Decloud
 * application: it consumes `DOCUMENT_CAPTURED` events from Kafka, dedupes +
 * enqueues processing jobs in PostgreSQL (`tenant_common.document_processing_jobs`),
 * fetches the captured object from Wasabi, validates ownership via the
 * tenant/firm-scoped `tenant_common.files` read, cross-checks the capture-time
 * sha256 and records the job's terminal status (QUEUED → PROCESSING →
 * PROCESSED / FAILED with automatic retries). No OCR / text extraction /
 * metadata extraction / classification / review-queue — that is downstream
 * work; this service only owns retrieval + validation + job lifecycle.
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(
    WasabiProperties::class,
    DocumentProcessingProperties::class,
    OcrProperties::class,
    ClassificationProperties::class,
    ClientMatchingProperties::class,
    ConfidenceProperties::class,
    FilingProperties::class
)
class CaptureServiceApplication {

    /**
     * Explicit [ObjectMapper] with the JSR-310 module: `occurredAt` in the
     * event payload is an RFC-3339 `Instant` (the Kotlin module alone leaves
     * `java.time` unbound).
     */
    @Bean
    fun objectMapper(): ObjectMapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .registerModule(JavaTimeModule())
}

fun main(args: Array<String>) {
    runApplication<CaptureServiceApplication>(*args)
}
