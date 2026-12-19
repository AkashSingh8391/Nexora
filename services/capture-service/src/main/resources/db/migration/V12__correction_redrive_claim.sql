-- =============================================================================
-- V12 (capture-service): cross-tenant recovery claim for the correction re-drive
-- (the EXCEPTION lane's "correction + retry" recovery).
--
-- This function is the live-PostgreSQL equivalent of
-- [com.nexora.capture.correction.CorrectionReDrive.claimCorrectionMadeDocuments]:
-- it selects every non-FILIED filing record that has a staff correction newer
-- than the record's last update. The Java sweep calls it through the same
-- native-claim probe pattern the V10 auto-file drain uses, and falls back to
-- the portable plain-SQL branch only on H2.
--
-- D-017 posture: the function runs SECURITY DEFINER so the nexora_app runtime
-- role (RLS force-on) does not block the cross-tenant read — exactly the
-- same pattern as V10's claim_unfiled_auto_processed_docs /
-- claim_unscored_classified_docs. The BYPASSRLS bypass is scoped to this
-- single claim; all placement + evaluation stays strictly tenant-scoped, bound
-- per claimed row in the Java sweep and cleared afterwards.
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.claim_correction_made_documents(max_rows INTEGER)
RETURNS TABLE (
    d_tenant_id     UUID,
    d_firm_id       UUID,
    d_document_id   UUID,
    d_corrected_by  UUID,
    d_field         VARCHAR
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    RETURN QUERY
    SELECT cf.tenant_id, cf.firm_id, cf.document_id, corr.corrected_by, corr.field
    FROM tenant_common.document_filing cf
    JOIN tenant_common.document_corrections corr
      ON corr.tenant_id = cf.tenant_id AND corr.document_id = cf.document_id
    WHERE cf.status IN ('PENDING','FAILED','EXCEPTION')
      AND corr.corrected_at > cf.updated_at
      AND EXISTS (SELECT 1 FROM tenant_common.files f
                  WHERE f.id = cf.document_id AND f.tenant_id = cf.tenant_id
                    AND f.firm_id = cf.firm_id AND f.deleted_at IS NULL)
    ORDER BY corr.corrected_at DESC, cf.id
    LIMIT max_rows;
END;
$$;

-- Ownership + EXECUTE grants (mirrors V10's guard + least-privilege posture).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        BEGIN
            ALTER FUNCTION tenant_common.claim_correction_made_documents(INTEGER)
                OWNER TO nexora_migrator;
        EXCEPTION WHEN insufficient_privilege THEN
            RAISE NOTICE 'could not reassign claim_correction_made_documents ownership to nexora_migrator';
        END;
    END IF;
END
$$;

REVOKE EXECUTE ON FUNCTION tenant_common.claim_correction_made_documents(INTEGER) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_app') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_correction_made_documents(INTEGER) TO nexora_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nexora_migrator') THEN
        GRANT EXECUTE ON FUNCTION tenant_common.claim_correction_made_documents(INTEGER) TO nexora_migrator;
    END IF;
END
$$;
