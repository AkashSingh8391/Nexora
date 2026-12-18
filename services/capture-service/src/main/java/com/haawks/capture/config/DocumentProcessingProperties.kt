package com.haawks.capture.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Tunables for the document-processing worker. Bound from `haawks.capture.*`
 * (application.yml) with env-overridable defaults.
 *
 * Retry model:
 *  - A RETRYABLE failure (Wasabi transient error, network blip) re-queues the
 *    job and increments `retries`.
 *  - When `retries` reaches [maxRetries] the job becomes terminal FAILED.
 *  - A TERMINAL failure (document not found / not owned by this firm / invalid
 *    payload / empty object) fails immediately regardless of [maxRetries].
 *
 * The scheduled drain path is optional: the Kafka listener is the primary
 * trigger; the drain exists to pick up QUEUED rows a crashed worker left
 * behind (or that accumulated while Kafka was down). Set
 * [drainEnabled] = false to disable it.
 */
@ConfigurationProperties(prefix = "haawks.capture")
data class DocumentProcessingProperties(
    /** Maximum automatic retry attempts for a retryable failure. A job that
     *  has already retried this many times goes terminal FAILED on the next
     *  retryable failure. Default 3. */
    val maxRetries: Int = 3,
    /** Base delay before a re-queued retry is eligible, in millis. Kept small
     *  for tests; the drain loop's interval dominates in practice. */
    val retryDelayMillis: Long = 1_000,
    /** Scheduled drain: claim + process stale QUEUED jobs. */
    val drainEnabled: Boolean = false,
    val drainPollMillis: Long = 15_000,
    /** How many QUEUED jobs a single drain tick may claim. */
    val drainBatchSize: Int = 20,
    /** D-017: a PROCESSING row older than this is reclaimed by the drain
     *  (its worker died mid-job). 5 minutes default — long enough that a
     *  healthy OCR run (document budget is up to 30 min, but the drain
     *  only re-drives, it never duplicates: the UNIQUE index + the OCR
     *  step's existsForEvent guard make a re-drive a safe no-op where it
     *  should be), short enough that a crashed worker's queue unsticks
     *  within a couple of ticks. */
    val drainStaleAfterMillis: Long = 300_000,
    /** When a worker can't reach the broker/DB it should back off this long
     *  before re-claiming (avoids a hot spin). */
    val failureBackoffMillis: Long = 30_000,
    /** V9 delayed retry: the scheduled tick that re-drives re-queued jobs
     *  whose backoff delay has elapsed. ON by default (a re-queued job is
     *  only claimable once `next_retry_at` has passed — the tick is what
     *  turns the delay into a re-process). The poll interval is
     *  [retryTickPollMillis]. */
    val retryTickEnabled: Boolean = true,
    val retryTickPollMillis: Long = 5_000,
    /** Cap the document size the worker will fetch from Wasabi, in bytes.
     *  Guards the worker from buffering an absurdly large object. */
    val maxDocumentBytes: Long = 250L * 1024 * 1024,

    // ── Metadata extraction (OcrMetadataExtractionService) ────────────────
    /** Publish a `DOCUMENT_METADATA_EXTRACTED` pointer event to
     *  `haawks.documents.metadata-extracted` after a successful extraction.
     *  On by default: the DB row is the source of truth and this event starts
     *  the downstream classification stage (§7)
     *  exists. A publish failure never fails the extraction either way. */
    val metadataPublishEnabled: Boolean = true,
    /** Hard cap on the input text handed to the extractor, in chars. Above
     *  it the text is truncated and flagged `TEXT_TRUNCATED` so a huge
     *  document never blocks the Kafka consumer (§10). */
    val maxTextChars: Int = 2_000_000,

    // ── OCR completion event (OcrCompletedPublisher) ───────────────────────
    /** Publish the `OCR_COMPLETED` event to `haawks.documents.ocr-completed`
     *  once the structured extraction result has been PERSISTED (publish
     *  after the store — never for a result that did not commit). Only
     *  SUCCESS / PARTIAL outcomes are published; a FAILED extraction is a
     *  terminal job failure and is never announced as completed. On by
     *  default; the DB row remains the source of truth and a publish failure
     *  never fails the job. */
    val ocrCompletedPublishEnabled: Boolean = true,

    // ── Malformed payload handling (MalformedPayloadService) ────────────────
    /** Forward undeliverable (unparseable / missing required keys) records
     *  to [com.haawks.capture.MalformedPayloadService.DLQ_TOPIC] instead of
     *  only counting + logging them. ON by default: "do not silently drop
     *  malformed production events" — the counter + WARN log always fire
     *  regardless; the DLQ forward is what makes an undeliverable record
     *  recoverable (re-drive from the DLQ / the logged offset). */
    val dlqEnabled: Boolean = true,

    // ── Classification + confidence pointer event ──────────────────────────
    /** Publish a `DOCUMENT_CLASSIFIED` pointer event to
     *  `haawks.documents.classified` after a classification/matching pass so
     *  the confidence-evaluation / review-queue stage can pick it up. On by
     *  default (the DB row is the source of truth); a publish failure never
     *  fails the classification. */
    val classifiedPublishEnabled: Boolean = true,

    // ── V10 auto-file drain (the high-confidence lane's recovery) ─────────
    /** Scheduled drain tick that places every AUTO-processed document which
     *  has no FILIED record yet (a lost Kafka event or a crash between the
     *  confidence write and the placement). ON by default to recover
     *  interrupted automatic filing. It is
     *  independent of `filing.auto-file-enabled` (which gates the main-line
     *  hook + the queue's approval hand-off). The drain tick calls
     *  [com.haawks.capture.filing.FilingService.fileAutoProcessed] and is
     *  thus bounded by that lane's own fail-closed gates. */
    val autoFileDrainEnabled: Boolean = true,
    /** Poll interval for the auto-file drain tick. */
    val autoFileDrainPollMillis: Long = 30_000,
    /** How many unfiled AUTO-processed documents one drain tick may claim. */
    val autoFileDrainBatchSize: Int = 20,
    /** Filing attempts after which a FAILED/EXCEPTION AUTO-file record is
     *  left for a human (its last error stays on the filing record); the
     *  drain stops claiming it. */
    val autoFileDrainMaxAttempts: Int = 3,

    /** Scheduled drain tick that RE-SCORES every LIVE classified document
     *  that has no confidence row — the "lost `DOCUMENT_CLASSIFIED` event"
     *  recovery (an uncertain document whose event was lost would otherwise
     *  never reach the review queue). ON by default like the retry tick
     *  (it enqueues nothing on its own — the confidence stage's existing
     *  rules decide). */
    val unscoredDrainEnabled: Boolean = true,
    /** Poll interval for the lost-event drain tick. */
    val unscoredDrainPollMillis: Long = 30_000,
    /** How many unscored classified documents one drain tick may claim. */
    val unscoredDrainBatchSize: Int = 20,

    // ── Correction re-drive (the EXCEPTION lane's recovery) ───────────────
    /** Scheduled sweep that re-arms the V10 auto-file drain's attempt
     *  budget for non-FILIED records that have a staff correction newer
     *  than their last filing update (§"correction + retry handling" for
     *  the 17/38 parked EXCEPTION records): it only resets `attempts`, so
     *  the existing drain completes the placement through the normal
     *  fail-closed lane (correction wins over extraction; undeterminable
     *  stays EXCEPTION — no new scoring, no thresholds touched). */
    val correctionReDriveEnabled: Boolean = true,
    /** Poll interval for the correction re-drive sweep. */
    val correctionReDrivePollMillis: Long = 60_000,
    /** How many records one re-drive sweep may re-arm. */
    val correctionReDriveBatchSize: Int = 20,

    // ── V14 stranded-capture recovery drain ────────────────────────────────
    /** Scheduled drain that re-drives every LIVE captured document that
     *  entered the processing pipeline (a `document_processing_jobs` row
     *  reached PROCESSED — the OCR-off strand — or terminal FAILED — the OCR
     *  engine failed) but has NO `document_classification` row: the
     *  classification → confidence → Staff Review Queue chain never ran for
     *  it, so it sat silently in the General Inbox. The drain re-drives each
     *  through the pipeline's own entry points (a text-less classification
     *  pass, then confidence evaluation + queue enqueue) so the stranded
     *  document surfaces for review. ON by default like the other recovery
     *  lanes; it enqueues nothing on its own — the confidence stage's
     *  existing rules decide. */
    val strandedDrainEnabled: Boolean = true,
    /** Poll interval for the stranded-capture recovery drain tick. */
    val strandedDrainPollMillis: Long = 30_000,
    /** How many unclassified captured documents one drain tick may claim. */
    val strandedDrainBatchSize: Int = 20,
)
