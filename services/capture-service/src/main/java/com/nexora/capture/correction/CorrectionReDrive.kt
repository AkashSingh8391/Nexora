package com.nexora.capture.correction

import com.nexora.capture.review.ReviewAuditRecorder
import com.nexora.shared.tenant.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * Correction-triggered re-drive (§"implement safe FY/category correction and
 * retry handling" — the EXCEPTION lane's recovery): a staff [CorrectionService]
 * correction (e.g. a `financialYear` / classification correction) makes a
 * previously-undeterminable destination determinable, but the V10 auto-file
 * drain's retry bound (`attempts >= maxAttempts`) has already stopped claiming
 * the old EXCEPTION records — without a re-drive they would stay parked at
 * the client-file root until a NEW upload happened to re-attempt them.
 *
 * This sweep RE-ARMS exactly the records whose state changed for the better:
 * every filing record that is still non-FILIED AND has a correction newer
 * than its last filing update (i.e. the drain's last claim saw no correction;
 * a correction that already made the drain complete the filing is excluded,
 * because `updated_at` moves on every attempt). Re-arming =
 * [com.nexora.capture.filing.FilingStore.resetAttempts] (a bounded, audited
 * reset to 0) — the existing V10 auto-file drain then places the document
 * through the normal fail-closed lane (correction wins over extraction, §2.B;
 * undeterminable stays EXCEPTION, no guess, §12). No thresholds, no new
 * scoring: only the claim budget is refreshed.
 *
 * Cross-tenant claim (D-017 drain posture, like the V10 ticks): the sweep
 * binds a tenant context PER CLAIMED ROW and clears it afterwards; all
 * placement stays strictly tenant-scoped in the drain itself.
 *
 * Gated by [DocumentProcessingProperties.correctionReDriveEnabled] (ON by
 * default, same posture as the other recovery drains — it enqueues and
 * places NOTHING on its own; the AUTO-FILE gate and the fail-closed
 * destination rules still own the placement).
 */
@Service
class CorrectionReDrive(
    private val jdbc: NamedParameterJdbcTemplate,
    private val filing: com.nexora.capture.filing.FilingStore,
    private val audit: ReviewAuditRecorder,
    private val props: com.nexora.capture.config.DocumentProcessingProperties
) {
    private val log = LoggerFactory.getLogger(CorrectionReDrive::class.java)

    /** V12 native-claim probe: identical posture to the V10 drains. */
    private val nativeClaimAvailable: Boolean by lazy {
        try {
            val row = jdbc.queryForMap(
                "SELECT COUNT(*) AS c FROM information_schema.routines " +
                    "WHERE routine_schema = 'tenant_common' " +
                    "AND routine_name = 'claim_correction_made_documents'",
                MapSqlParameterSource()
            )
            row["c"] != null && (row["c"] as Number).toLong() > 0
        } catch (_: Exception) {
            false
        }
    }

    @Scheduled(fixedDelayString = "\${nexora.capture.correction-re-drive-poll-millis:60000}")
    fun correctionReDriveTick() {
        runCorrectionReDriveOnce()
    }

    /** One re-drive sweep: re-arms every correction-made-determinable record.
     *  Exposed (and no-gate) so a test / ops re-drive can run exactly one
     *  sweep. Returns the number of records re-armed. */
    fun runCorrectionReDriveOnce(): Int {
        if (!props.correctionReDriveEnabled) {
            log.debug("correction re-drive: disabled — skipping sweep")
            return 0
        }
        val claimed = claimCorrectionMadeDocuments(props.correctionReDriveBatchSize)
        var rearmed = 0
        for (row in claimed) {
            TenantContext.set(row.tenantId, row.firmId)
            try {
                val reset = filing.resetAttempts(row.documentId, row.tenantId, row.firmId)
                if (reset > 0) {
                    rearmed++
                    audit.record(
                        action = ReviewAuditRecorder.Actions.FILING_RETRY,
                        resourceType = "document_filing",
                        details = mapOf(
                            "documentId" to row.documentId,
                            "firmId" to row.firmId,
                            "field" to row.field,
                            "lane" to "correction re-drive: attempts re-armed for the auto-file drain"
                        ),
                        actorUserId = row.correctedBy,
                        resourceId = row.documentId
                    )
                }
            } catch (e: Exception) {
                // A re-arm failure re-tries next sweep (the correction is
                // still newer than the filing row); no false success.
                log.warn(
                    "correction re-drive: document {} re-arm failed — left for next sweep: {}",
                    row.documentId, e.message, e
                )
            } finally {
                TenantContext.clear()
            }
        }
        return rearmed
    }

    /**
     * The cross-tenant claim (no [TenantContext] bound — the D-017 drain
     * posture): non-FILIED filing records with a correction newer than the
     * record's last update, newest-first. On PostgreSQL with the V12 native
     * function (SECURITY DEFINER) the claim bypasses RLS — the same pattern
     * as the V10 auto-file drain. On H2 (no PL/pgSQL) the portable plain-SQL
     * branch runs as-is.
     */
    private fun claimCorrectionMadeDocuments(maxRows: Int): List<ClaimRow> {
        check(TenantContext.tenantId() == null) {
            "claimCorrectionMadeDocuments is a tenant-LESS drain claim — refusing a bound context"
        }
        if (nativeClaimAvailable) return nativeClaim(maxRows)
        return portableClaim(maxRows)
    }

    /** V12 SECURITY DEFINER function (PostgreSQL, RLS-safe). */
    private fun nativeClaim(maxRows: Int): List<ClaimRow> =
        jdbc.query(
            "SELECT d_tenant_id AS tenant_id, d_firm_id AS firm_id, " +
                "d_document_id AS document_id, d_corrected_by AS corrected_by, " +
                "d_field AS field " +
                "FROM tenant_common.claim_correction_made_documents(:maxRows)",
            MapSqlParameterSource().addValue("maxRows", maxRows),
            { rs, _ ->
                ClaimRow(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    correctedBy = rs.getString("corrected_by"),
                    field = rs.getString("field")
                )
            }
        )

    /** H2-only portable edition (plain SQL, no RLS on H2). */
    private fun portableClaim(maxRows: Int): List<ClaimRow> =
        jdbc.query(
            "SELECT cf.tenant_id AS tenant_id, cf.firm_id AS firm_id, " +
                "cf.document_id AS document_id, corr.corrected_by AS corrected_by, " +
                "corr.field AS field " +
                "FROM tenant_common.document_filing cf " +
                "JOIN tenant_common.document_corrections corr " +
                "  ON corr.tenant_id = cf.tenant_id AND corr.document_id = cf.document_id " +
                "WHERE cf.status IN ('PENDING','FAILED','EXCEPTION') " +
                "  AND corr.corrected_at > cf.updated_at " +
                "  AND EXISTS (SELECT 1 FROM tenant_common.files f " +
                "               WHERE f.id = cf.document_id AND f.tenant_id = cf.tenant_id " +
                "                 AND f.firm_id = cf.firm_id AND f.deleted_at IS NULL) " +
                "ORDER BY corr.corrected_at DESC, cf.id " +
                "LIMIT :maxRows",
            MapSqlParameterSource().addValue("maxRows", maxRows),
            { rs, _ ->
                ClaimRow(
                    tenantId = rs.getString("tenant_id"),
                    firmId = rs.getString("firm_id"),
                    documentId = rs.getString("document_id"),
                    correctedBy = rs.getString("corrected_by"),
                    field = rs.getString("field")
                )
            }
        )

    private data class ClaimRow(
        val tenantId: String,
        val firmId: String,
        val documentId: String,
        val correctedBy: String?,
        val field: String
    )
}
