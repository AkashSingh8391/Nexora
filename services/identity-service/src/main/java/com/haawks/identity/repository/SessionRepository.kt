package com.haawks.identity.repository

import com.haawks.identity.domain.Session
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.*

interface SessionRepository : JpaRepository<Session, UUID> {

    fun findByTokenHash(tokenHash: String): Session?

    fun findByUserIdAndRevokedAtIsNull(userId: UUID): List<Session>

    @Modifying
    @Transactional
    @Query("UPDATE Session s SET s.revokedAt = :now WHERE s.userId = :userId AND s.revokedAt IS NULL")
    fun revokeAllForUser(@Param("userId") userId: UUID, @Param("now") now: Instant): Int

    @Modifying
    @Transactional
    @Query("DELETE FROM Session s WHERE s.expiresAt < :now")
    fun deleteExpired(@Param("now") now: Instant): Int
}
