package com.nexora.core.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nexora.core.controller.CreateFirmRequest
import com.nexora.core.controller.FirmResponse
import com.nexora.core.exception.NotFoundException
import com.nexora.shared.tenant.TenantContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.time.Instant
import java.util.*

/**
 * Tenant-scoped firm records. Cross-tenant access is impossible by
 * construction: every query is pinned to the caller's tenant from
 * [TenantContext] (set by the auth layer from the verified JWT, never
 * from client-supplied headers), matching the TeamService pattern.
 * A firmId from another tenant therefore simply does not exist here —
 * the doc's rule "cross-tenant queries return nothing, not an error".
 */
@Service
class FirmService(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    private val objectMapper = jacksonObjectMapper()

    private fun tenant(): UUID =
        UUID.fromString(TenantContext.tenantId() ?: throw IllegalArgumentException("Missing tenant context"))

    fun create(req: CreateFirmRequest): FirmResponse {
        // MVP stub: the firm row is created by identity-service on register
        // (tenant_common.firms + onboarding_profile). A production wire would
        // emit a Kafka event here; return the caller's context so the
        // endpoint stays usable without it.
        val now = Instant.now().toString()
        return FirmResponse(
            id = UUID.randomUUID().toString(),
            name = req.name,
            companyNumber = req.companyNumber,
            city = req.city,
            postcode = req.postcode,
            country = req.country ?: "GB",
            email = req.email,
            createdAt = now,
            onboardingProfile = null
        )
    }

    /** Tenant-scoped read; null when the firm doesn't belong to the caller's tenant. */
    fun get(firmId: String): FirmResponse? {
        val fid: UUID = try {
            UUID.fromString(firmId)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val rows = jdbc.queryForList(
            """
                SELECT id, name, company_number AS companyNumber, city, postcode, country, email,
                       created_at AS createdAt, onboarding_profile::text AS onboardingProfile
                FROM tenant_common.firms
                WHERE id = :id AND tenant_id = :t
            """.trimIndent(),
            // Both bound as UUID objects: firms.id / tenant_id are uuid columns
            // (Postgres has no implicit text=uuid comparison).
            mapOf("id" to fid, "t" to tenant())
        )
        val row = rows.firstOrNull() ?: return null
        val profileJson = row["onboardingProfile"] as? String
        val profile = profileJson?.let {
            try { objectMapper.readValue(it, Map::class.java) as? Map<*, *> ?: null } catch (e: Exception) { null }
        }
        return FirmResponse(
            id = row["id"].toString(),
            name = row["name"].toString(),
            companyNumber = row["companyNumber"]?.toString(),
            city = row["city"]?.toString(),
            postcode = row["postcode"]?.toString(),
            country = row["country"]?.toString() ?: "GB",
            email = row["email"]?.toString(),
            createdAt = (row["createdAt"] as? OffsetDateTime)?.toString()
                ?: (row["createdAt"] as? java.sql.Timestamp)?.toInstant().toString(),
            onboardingProfile = profile?.entries?.associate { it.key.toString() to (it.value?.toString() ?: "") }
        )
    }

    // ── Drive v2 (V28): firm-level storage / sharing / retention settings ──

    /** The caller firm's drive + sharing settings (dashboard + Settings UI). */
    data class FirmSettings(
        val recycleBinRecoveryDays: Int,
        val shareWatermarkEnabled: Boolean,
        val shareLinkMaxExpiryDays: Int?,
        val storageQuotaBytes: Long
    )

    fun getSettings(): FirmSettings {
        val fid = UUID.fromString(com.nexora.shared.tenant.TenantContext.firmId()!!)
        val row = jdbc.query(
            """
            SELECT recycle_bin_recovery_days, share_watermark_enabled,
                   share_link_max_expiry_days, storage_quota_bytes
            FROM tenant_common.firms WHERE id = :fid
            """.trimIndent(),
            mapOf("fid" to fid)
        ) { rs, _ ->
            val maxExp = rs.getInt("share_link_max_expiry_days")
            FirmSettings(
                recycleBinRecoveryDays = rs.getInt("recycle_bin_recovery_days"),
                shareWatermarkEnabled = rs.getBoolean("share_watermark_enabled"),
                shareLinkMaxExpiryDays = if (rs.wasNull()) null else maxExp,
                storageQuotaBytes = rs.getLong("storage_quota_bytes")
            )
        }.firstOrNull() ?: throw NotFoundException("Firm not found")
        return row
    }

    /** Update the caller firm's drive + sharing settings (firm:write).
     *  Each field is optional: a null field keeps its current value, so the
     *  Settings UI can PATCH one concern at a time. */
    @Transactional
    fun updateSettings(
        recycleBinRecoveryDays: Int?,
        shareWatermarkEnabled: Boolean?,
        shareLinkMaxExpiryDays: Int?,
        storageQuotaBytes: Long?
    ): FirmSettings {
        val fid = UUID.fromString(com.nexora.shared.tenant.TenantContext.firmId()!!)
        if (recycleBinRecoveryDays != null) require(recycleBinRecoveryDays in 1..365) {
            "recycleBinRecoveryDays must be 1-365"
        }
        if (shareLinkMaxExpiryDays != null) require(shareLinkMaxExpiryDays in 1..3650) {
            "shareLinkMaxExpiryDays must be 1-3650"
        }
        if (storageQuotaBytes != null) require(storageQuotaBytes in 0..Long.MAX_VALUE) {
            "storageQuotaBytes must be >= 0 (0 = no limit)"
        }
        jdbc.update(
            """
            UPDATE tenant_common.firms
            SET recycle_bin_recovery_days = COALESCE(:days, recycle_bin_recovery_days),
                share_watermark_enabled  = COALESCE(:wm, share_watermark_enabled),
                share_link_max_expiry_days = COALESCE(:maxExp, share_link_max_expiry_days),
                storage_quota_bytes      = COALESCE(:quota, storage_quota_bytes),
                updated_at = NOW()
            WHERE id = :fid
            """.trimIndent(),
            mapOf(
                "days" to recycleBinRecoveryDays,
                "wm" to shareWatermarkEnabled,
                "maxExp" to shareLinkMaxExpiryDays,
                "quota" to storageQuotaBytes,
                "fid" to fid
            )
        )
        return getSettings()
    }

    // ── Drive v2 (V28): firm-wide storage aggregate (dashboard panel, §5) ──

    /** Used / available across the firm's live documents (all client files),
     *  against the firm quota (0 = unlimited). The dashboard's storage panel
     *  reads this; the drive's per-client-file view uses DocumentOpsService. */
    data class FirmStorageUsage(val usedBytes: Long, val documentCount: Int, val quotaBytes: Long)

    @Transactional(readOnly = true)
    fun storageUsage(): FirmStorageUsage {
        val fid = UUID.fromString(com.nexora.shared.tenant.TenantContext.firmId()!!)
        val row = jdbc.query(
            """
            SELECT COALESCE(SUM(size_bytes), 0) AS used, COUNT(*) AS n
            FROM tenant_common.files
            WHERE firm_id = :fid AND deleted_at IS NULL
            """.trimIndent(),
            mapOf("fid" to fid)
        ) { rs, _ -> mapOf("used" to rs.getLong("used"), "n" to rs.getInt("n")) }.first()
        val quota = jdbc.query(
            "SELECT storage_quota_bytes FROM tenant_common.firms WHERE id = :fid",
            mapOf("fid" to fid)
        ) { rs, _ -> rs.getLong("storage_quota_bytes") }.firstOrNull() ?: 0L
        return FirmStorageUsage(row["used"] as Long, row["n"] as Int, quota)
    }

    /** All firms of the caller's tenant (never across tenants). */
    fun listAll(): List<FirmResponse> {
        val rows = jdbc.queryForList(
            """
                SELECT id, name, company_number AS companyNumber, city, postcode, country, email,
                       created_at AS createdAt
                FROM tenant_common.firms
                WHERE tenant_id = :t
                ORDER BY name
            """.trimIndent(),
            mapOf("t" to tenant())
        )
        return rows.map { r ->
            FirmResponse(
                id = r["id"].toString(),
                name = r["name"].toString(),
                companyNumber = r["companyNumber"]?.toString(),
                city = r["city"]?.toString(),
                postcode = r["postcode"]?.toString(),
                country = r["country"]?.toString() ?: "GB",
                email = r["email"]?.toString(),
                createdAt = (r["createdAt"] as? OffsetDateTime)?.toString()
                    ?: (r["createdAt"] as? java.sql.Timestamp)?.toInstant().toString(),
                onboardingProfile = null
            )
        }
    }
}
