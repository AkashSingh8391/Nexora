package com.haawks.identity.repository

import com.haawks.identity.domain.AuditEvent
import org.springframework.data.jpa.repository.JpaRepository
import java.time.Instant
import java.util.*

interface AuditEventRepository : JpaRepository<AuditEvent, UUID> {

    fun findByTenantIdAndOccurredAtAfter(tenantId: UUID, after: Instant): List<AuditEvent>

    /** All linked events for a tenant (chain_seq present), used to recompute + verify the chain. */
    fun findByTenantIdAndChainSeqIsNotNull(tenantId: UUID): List<AuditEvent>

    /** The current chain head (highest linked seq) for a tenant, or null when none yet. */
    fun findTopByTenantIdAndChainSeqIsNotNullOrderByChainSeqDesc(tenantId: UUID): AuditEvent?
}
