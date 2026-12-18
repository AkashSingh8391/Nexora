package com.haawks.shared.audit

import java.security.MessageDigest

/**
 * Canonical SHA-256 hash-chain helpers for the tamper-evident audit log.
 *
 * Every chained audit event carries `chain_seq`, `previous_hash` and
 * `event_hash`. `event_hash` is the SHA-256 of a canonical concatenation
 * that includes the previous hash, so any historical edit changes the whole
 * chain from that point on. Every service that writes the shared
 * `tenant_common.audit_events` table MUST compute the hash with this helper,
 * or the chains won't verify across services.
 *
 * The pre-image is designed to round-trip through storage losslessly, which is
 * what makes verify-after-persist work:
 *   - `occurred_at` enters as **epoch seconds** (a stable integer), never an
 *     ISO string — Postgres timestamptz truncation and timezone rendering
 *     can't break the match.
 *   - `details` must be stored **exactly as hashed**: the column is TEXT
 *     (migrated from JSONB in V5/V6) so the stored bytes equal the input.
 *   - every field is emitted at a **fixed position** (nulls as ''), so the
 *     re-seal SQL (V6) can rebuild the pre-image identically.
 */
object AuditHashing {

    /** 64 zero chars — the genesis previous_hash for a tenant's first event. */
    val GENESIS: String = "0000000000000000000000000000000000000000000000000000000000000000"

    /** SHA-256 hex of a UTF-8 string. */
    fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /**
     * Canonical pre-image for one event. Fixed field order and a `|`
     * separator; nulls become '' in place (positions never shift). SQL
     * re-seal (V6) builds the same string:
     *
     *   prev || '|' || seq || '|' || action || '|' || resource_type
     *        || '|' || coalesce(resource_id,'') || '|' || coalesce(actor_user_id,'')
     *        || '|' || actor_type || '|' || coalesce(details,'') || '|' || epoch_sec
     */
    fun canonical(
        previousHash: String,
        chainSeq: Long,
        action: String,
        resourceType: String,
        resourceId: String?,
        actorUserId: String?,
        actorType: String,
        details: String,
        occurredEpochSec: Long
    ): String =
        listOf(
            previousHash,
            chainSeq.toString(),
            action,
            resourceType,
            resourceId ?: "",
            actorUserId ?: "",
            actorType,
            details,
            occurredEpochSec.toString()
        ).joinToString("|")

    /** event_hash = SHA-256 of the canonical pre-image. */
    fun eventHash(
        previousHash: String,
        chainSeq: Long,
        action: String,
        resourceType: String,
        resourceId: String?,
        actorUserId: String?,
        actorType: String,
        details: String,
        occurredEpochSec: Long
    ): String = sha256(
        canonical(previousHash, chainSeq, action, resourceType, resourceId, actorUserId, actorType, details, occurredEpochSec)
    )
}
