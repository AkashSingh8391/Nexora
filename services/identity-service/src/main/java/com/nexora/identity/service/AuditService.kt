package com.nexora.identity.service

import com.nexora.identity.domain.AuditEvent
import com.nexora.identity.repository.AuditEventRepository
import com.nexora.shared.audit.AuditChain
import com.nexora.shared.audit.AuditHashing
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Tamper-evident audit writer.
 *
 * Two kinds of event:
 *  - Tenant-scoped security events (login/logout/register/refresh/team):
 *    each links to the previous via a per-tenant SHA-256 chain
 *    (`chain_seq`/`previous_hash`/`event_hash`), so any historical edit
 *    breaks the chain from that point on.
 *  - Pre-tenant security events (OTP, before any firm exists): self-sealed
 *    (an `event_hash` with a genesis previous_hash, no chain position),
 *    because there is no tenant to chain into yet.
 */
@Service
class AuditService(private val repository: AuditEventRepository) {

    object Actions {
        const val ACCOUNT_CREATED = "auth.account_created"
        const val LOGIN_SUCCESS = "auth.login_success"
        const val LOGIN_FAILED = "auth.login_failed"
        const val REFRESH_ROTATED = "auth.refresh_rotated"
        const val LOGOUT = "auth.logout"
        const val OTP_SENT = "auth.otp_sent"
        const val OTP_VERIFIED = "auth.otp_verified"
        const val OTP_INVALID = "auth.otp_invalid"
        const val EMAIL_CODE_SENT = "auth.email_code_sent"
        const val EMAIL_VERIFIED = "auth.email_verified"
        const val PASSWORD_CHANGED = "auth.password_changed"
        const val PASSWORD_RESET = "auth.password_reset"
        const val SESSIONS_REVOKED = "auth.sessions_revoked"
        const val LOGIN_CODE_SENT = "auth.login_code_sent"
        const val LOGIN_CODE_INVALID = "auth.login_code_invalid"
        const val SUSPENDED = "user.suspended"
        const val MFA_ENFORCED = "security.mfa_enforced"
        const val DEVICE_ENROLLED = "device.enrolled"
        const val DEVICE_REVOKED = "device.revoked"
        const val AUTO_LOCK_SET = "user.auto_lock_set"
    }

    object Resources {
        const val USER = "user"
        const val FIRM = "firm"
        const val SESSION = "session"
        const val ROLE = "role"
        const val OTP = "otp"
    }

    object Actors {
        const val USER = "USER"
        const val SYSTEM = "SYSTEM"
    }

    /** Sentinel chain position for self-sealed (pre-tenant) events. */
    private val SELF_SEALED_SEQ = -1L

    /** Per-tenant lock: two concurrent records must not fork the chain. */
    private val tenantLocks = ConcurrentHashMap<UUID, Any>()
    private fun lockFor(tenantId: UUID): Any =
        tenantLocks.computeIfAbsent(tenantId) { Any() }

    /** Record a tenant-scoped, chain-linked security event. */
    fun record(
        tenantId: UUID,
        firmId: UUID,
        action: String,
        resourceType: String,
        actorUserId: UUID? = null,
        actorType: String = Actors.USER,
        resourceId: UUID? = null,
        details: String = "{}",
        ipAddress: String? = null,
        userAgent: String? = null
    ) {
        // Truncate to whole seconds: Postgres stores timestamptz at microsecond
        // precision; a whole-second value round-trips exactly, so the stored
        // row and the hashed pre-image can never drift (even at 999µs boundaries).
        val occurredAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val (prevHash, seq) = nextChainState(tenantId)

        val event = AuditEvent(
            tenantId = tenantId,
            firmId = firmId,
            actorUserId = actorUserId,
            actorType = actorType,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            ipAddress = ipAddress,
            userAgent = userAgent,
            details = details,
            occurredAt = occurredAt,
            chainSeq = seq,
            previousHash = prevHash,
            eventHash = null // set below once seq/prev are known
        )
        event.eventHash = eventHash(prevHash, seq, event, details, occurredAt)
        repository.save(event)
    }

    /**
     * Record a pre-tenant security event (no firm context yet, e.g. OTP).
     * It self-seals: an `event_hash` is computed but there is no chain
     * position to link to, so `chain_seq` stays null.
     */
    fun recordSelfSealed(
        action: String,
        resourceType: String,
        details: String,
        actorType: String = Actors.SYSTEM,
        ipAddress: String? = null,
        userAgent: String? = null
    ) {
        val occurredAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        val prevHash = AuditHashing.GENESIS

        val event = AuditEvent(
            tenantId = null,
            firmId = null,
            actorUserId = null,
            actorType = actorType,
            action = action,
            resourceType = resourceType,
            details = details,
            ipAddress = ipAddress,
            userAgent = userAgent,
            occurredAt = occurredAt,
            chainSeq = null, // pre-tenant: excluded from chain verification
            previousHash = prevHash,
            eventHash = null
        )
        event.eventHash = eventHash(prevHash, SELF_SEALED_SEQ, event, details, occurredAt)
        repository.save(event)
    }

    /**
     * Hash at SECOND precision: Postgres timestamptz round-trips sub-second
     * values differently than the JVM's Instant, so the pre-image carries
     * `epochSecond` — the only field that survives storage byte-identically.
     */
    private fun eventHash(prev: String, seq: Long, e: AuditEvent, details: String, occurredAt: Instant): String =
        AuditHashing.eventHash(
            previousHash = prev,
            chainSeq = seq,
            action = e.action,
            resourceType = e.resourceType,
            resourceId = e.resourceId?.toString(),
            actorUserId = e.actorUserId?.toString(),
            actorType = e.actorType,
            details = details,
            occurredEpochSec = occurredAt.epochSecond
        )

    /**
     * The previous hash + next seq for this tenant, read under the tenant lock
     * so a concurrent `record` in the same JVM can't interleave between the
     * read and the write. (The DB unique index on (tenant_id, chain_seq) is
     * the cross-JVM backstop; the lock is the fast path.)
     */
    private fun nextChainState(tenantId: UUID): Pair<String, Long> {
        synchronized(lockFor(tenantId)) {
            val head = repository.findTopByTenantIdAndChainSeqIsNotNullOrderByChainSeqDesc(tenantId)
            val seq = (head?.chainSeq ?: 0L) + 1L
            val prev = head?.eventHash ?: AuditHashing.GENESIS
            return Pair(prev, seq)
        }
    }

    /**
     * Recompute the whole tenant chain from genesis and report the first link
     * that no longer matches (a historical edit shows up here). `null` broken
     * position = chain intact. Only considers linked rows (chainSeq != null).
     */
    fun verifyChain(tenantId: UUID): ChainVerification {
        val rows = repository.findByTenantIdAndChainSeqIsNotNull(tenantId)
            .sortedBy { it.chainSeq!! }
            .map {
                AuditChain.Row(
                    chainSeq = it.chainSeq!!,
                    previousHash = it.previousHash,
                    eventHash = it.eventHash,
                    action = it.action,
                    resourceType = it.resourceType,
                    resourceId = it.resourceId?.toString(),
                    actorUserId = it.actorUserId?.toString(),
                    actorType = it.actorType,
                    details = it.details,
                    occurredEpochSec = it.occurredAt.epochSecond
                )
            }
        val brokenAt = AuditChain.verify(rows)
        return ChainVerification(ok = brokenAt == null, events = rows.size, brokenAtSeq = brokenAt)
    }

    data class ChainVerification(
        val ok: Boolean,
        val events: Int,
        /** chain_seq of the first broken link, or null when the chain is intact. */
        val brokenAtSeq: Long?
    )
}
