package com.nexora.core.email

import java.time.Instant
import java.util.UUID

/**
 * A claimed, undispatched outbox event (the result of
 * `tenant_common.claim_outbox_events`). Carries enough to render and send
 * one email, plus the retry state the dispatcher uses for backoff.
 */
data class OutboxEvent(
    val eventId: UUID,
    val tenantId: UUID,
    val aggregateType: String,
    val aggregateId: UUID,
    val eventType: String,
    /** Event-specific JSON (recipient, firm, role, action…). Never logged whole. */
    val payload: Map<String, Any?>,
    val retryCount: Int,
    /** Claim stamp (`next_attempt_at` as set by the claim). Passed back to
     *  [OutboxEventStore.finish] so a crashed dispatcher's late finish
     *  no-ops when the row has since been reclaimed. */
    val claimedAt: Instant
)

/** Dispatch outcomes the `tenant_common.finish_outbox_event` function accepts. */
object OutboxStatus {
    const val PENDING = "PENDING"
    const val PROCESSING = "PROCESSING"
    const val SENT = "SENT"
    const val RETRY = "RETRY"
    const val FAILED = "FAILED"
    const val SKIPPED = "SKIPPED"
}
