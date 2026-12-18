package com.haawks.capture.event

/**
 * The `DOCUMENT_CAPTURED` event contract — now a shared type.
 *
 * P0-1 introduced the producer side (core-app's capture outbox →
 * `haawks.documents.captured`), so the wire shape is defined ONCE in
 * `java-shared` ([com.haawks.shared.event.DocumentCapturedEvent], the
 * canonical home both the producer and this consumer serialize against)
 * and re-exported here as a type alias so every existing import of
 * `com.haawks.capture.event.DocumentCapturedEvent` — consumer, pipeline
 * and tests — is unchanged. The alias keeps the package-local reference
 * shape while the data class (fields, `EVENT_TYPE`, `TOPIC`, JSON
 * shape) is the single shared definition.
 *
 * The pipeline's own topic constant (`DocumentCaptureProcessingService.DOCUMENT_CAPTURED_TOPIC`)
 * stays where the `@KafkaListener` annotation needs it (a compile-time
 * constant on the listener class); it holds the same value as
 * [com.haawks.shared.event.DocumentCapturedEvent.TOPIC].
 */
typealias DocumentCapturedEvent = com.haawks.shared.event.DocumentCapturedEvent
