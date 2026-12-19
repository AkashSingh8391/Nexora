-- =============================================================================
-- V16: Firm-level professional verification (SA queue approves FIRMS, not members)
--
-- Member approval moved to the FIRM workspace (Firm Admin approves/rejects
-- PENDING_APPROVAL members — team.member_approved / team.member_rejected).
-- The platform-ops queue keeps its PRD §14.1 role only: approving the FIRM's
-- professional verification. This migration adds the firm's status column
-- and the cross-tenant write path for it.
--
-- The legacy V14 member bulk-activation function
-- (platform_ops_approve_users) is intentionally left in place — shared team
-- DBs may still run older builds — but core-app no longer calls it.
-- =============================================================================

ALTER TABLE tenant_common.firms
    ADD COLUMN IF NOT EXISTS verification_status VARCHAR(50) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN IF NOT EXISTS verified_at TIMESTAMPTZ;

-- Extend the V12/V13 read-model view with the verification fields so the
-- runtime role can see them cross-tenant (the only sanctioned read path).
DROP VIEW IF EXISTS tenant_common.platform_ops_firms;
CREATE VIEW tenant_common.platform_ops_firms AS
SELECT
    f.id                              AS firm_id,
    f.tenant_id,
    f.name                            AS firm_name,
    f.company_number,
    f.city,
    f.postcode,
    f.country,
    f.email                            AS firm_email,
    f.created_at                       AS firm_created_at,
    f.verification_status,
    f.verified_at,
    (SELECT count(*) FROM tenant_common.users u
      WHERE u.firm_id = f.id AND u.deleted_at IS NULL)        AS member_count,
    (SELECT count(*) FROM tenant_common.users u
      WHERE u.firm_id = f.id AND u.deleted_at IS NULL
        AND u.status = 'PENDING')                             AS pending_count,
    s.plan_tier,
    s.status                         AS subscription_status,
    s.current_period_end,
    s.cancel_at_period_end
FROM tenant_common.firms f
LEFT JOIN tenant_common.subscriptions s ON s.firm_id = f.id
WHERE f.deleted_at IS NULL;

-- Cross-tenant write: approve a firm's professional verification. Mirrors
-- the V14 privilege model — SECURITY DEFINER, owned by the migration role
-- (BYPASSRLS in production, superuser in local dev); the runtime role only
-- ever EXECUTEs it. Narrow contract: PENDING → APPROVED on the named firm
-- while the row is live; a re-approve returns 0, never an error.
CREATE OR REPLACE FUNCTION tenant_common.platform_ops_approve_firm_verification(firm_id uuid)
RETURNS integer
LANGUAGE sql
SECURITY DEFINER
AS $$
    WITH approved AS (
        UPDATE tenant_common.firms f
           SET verification_status = 'APPROVED',
               verified_at         = NOW(),
               updated_at          = NOW()
         WHERE f.id = platform_ops_approve_firm_verification.firm_id
           AND f.verification_status = 'PENDING'
           AND f.deleted_at IS NULL
        RETURNING 1
    )
    SELECT count(*) FROM approved;
$$;

DO $$
BEGIN
    BEGIN
        GRANT EXECUTE ON FUNCTION tenant_common.platform_ops_approve_firm_verification(uuid)
              TO nexora_app, nexora_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
END $$;
