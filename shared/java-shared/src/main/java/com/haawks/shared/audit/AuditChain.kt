package com.haawks.shared.audit

/**
 * The verification half of the tamper-evident chain, shared by every service
 * that writes to `tenant_common.audit_events` (identity, core-app).
 *
 * A `Row` is one CHAINED event (chain_seq != null). Verify walks from genesis
 * and recomputes each link; the first mismatch is the answer. Pre-tenant
 * self-sealed events (chain_seq null) are excluded — they carry their own
 * event_hash against genesis but are not part of any tenant's chain.
 */
object AuditChain {

    /** One chained audit row, already projected to the fields the hash covers. */
    data class Row(
        val chainSeq: Long,
        val previousHash: String?,
        val eventHash: String?,
        val action: String,
        val resourceType: String,
        val resourceId: String?,
        val actorUserId: String?,
        val actorType: String,
        val details: String,
        /** Stored as timestamptz → epoch seconds (second-precision round-trips; ISO strings don't). */
        val occurredEpochSec: Long
    )

    /**
     * @param events the tenant's chained rows in ascending chain_seq order.
     * @return the chain_seq of the first broken link, or null when intact.
     * A row with a null eventHash counts as broken (legacy / unsealed row
     * entered the chain).
     */
    fun verify(events: List<Row>): Long? {
        var prev = AuditHashing.GENESIS
        for (e in events) {
            if (e.eventHash == null) return e.chainSeq
            val expected = AuditHashing.eventHash(
                previousHash = prev,
                chainSeq = e.chainSeq,
                action = e.action,
                resourceType = e.resourceType,
                resourceId = e.resourceId,
                actorUserId = e.actorUserId,
                actorType = e.actorType,
                details = e.details,
                occurredEpochSec = e.occurredEpochSec
            )
            if (expected != e.eventHash || e.previousHash != prev) return e.chainSeq
            prev = e.eventHash
        }
        return null
    }
}
