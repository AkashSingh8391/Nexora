package com.haawks.connector

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule
import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Sprint 5 slice 1 — the connector framework + bulk import service.
 *
 * This service OWNS the source boundary: it authenticates firm-consented
 * external sources (the generic SPI in [com.haawks.connector.spi] — today
 * the local-folder demo provider; the SaaS connectors land in a later
 * slice), keeps the connection registry (connect / disconnect / status,
 * sealed into the shared audit chain), and runs the F5 bulk channel:
 * folder-tree / ZIP import that is resumable, de-duplicated by content
 * hash, and reconciled (source items vs captured vs skipped vs failed).
 *
 * It is deliberately a "dumb" boundary: every captured document is
 * handed off to the EXISTING pipeline — a `files` + `document_captures`
 * + `outbox_events(document.captured)` commit in one transaction, which
 * core-app's OutboxDispatcher then delivers to
 * `haawks.documents.captured` exactly like the upload channel. No second
 * producer, no second consumer, no bypass of the capture pipeline.
 *
 * @EnableScheduling drives the bulk-import drain runner (D-017-style:
 * off by default; the `haawks.connector.bulk.drain-enabled` flag gates it).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
class ConnectorServiceApplication {

    /**
     * Explicit [ObjectMapper] (Boot 4 moved the Jackson autoconfigure out
     * of spring-boot-autoconfigure — the same reason capture-service's
     * application class ships one): the audit recorder + the outbox
     * payload writer need a bean, and the JSR-310 + Kotlin modules keep
     * `java.time` values in detail maps serialisable.
     */
    @Bean
    fun objectMapper(): ObjectMapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .registerModule(JavaTimeModule())
}

fun main(args: Array<String>) {
    SpringApplication.run(ConnectorServiceApplication::class.java, *args)
}
