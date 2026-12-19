-- =============================================================================
-- V17: Firm verification completes the firm's activation end-to-end.
--
-- V16 only flipped firms.verification_status (PENDING → APPROVED). The
-- firm's users stayed PENDING, so the firm admin still saw the "Pending"
-- banner at login. This replaces the V16 function with one that ALSO
-- activates the firm's PENDING users (status → ACTIVE), which is what
-- "the firm dashboard now shows Active" actually requires:
--
--   * firm row:  verification_status PENDING → APPROVED, verified_at set
--   * users:     PENDING → ACTIVE for the named firm (live rows only)
--
-- PENDING_APPROVAL / REJECTED / SUSPENDED users are NOT touched — member
-- approval is the Firm Admin's own flow (team.member_approved), and the
-- function returns the number of firm rows approved (1 on a real
-- transition, 0 on re-verify) so a second click stays a no-op, never an
-- error. Same privilege model as V14/V16: SECURITY DEFINER, owned by the
-- migration role; the runtime role only EXECUTEs it.
-- =============================================================================

CREATE OR REPLACE FUNCTION tenant_common.platform_ops_approve_firm_verification(firm_id uuid)
RETURNS integer
LANGUAGE sql
SECURITY DEFINER
AS $$
    WITH firm AS (
        UPDATE tenant_common.firms f
           SET verification_status = 'APPROVED',
               verified_at         = NOW(),
               updated_at          = NOW()
         WHERE f.id = platform_ops_approve_firm_verification.firm_id
           AND f.verification_status = 'PENDING'
           AND f.deleted_at IS NULL
        RETURNING f.id
    ),
    activated AS (
        UPDATE tenant_common.users u
           SET status     = 'ACTIVE',
               updated_at = NOW()
         WHERE u.firm_id = platform_ops_approve_firm_verification.firm_id
           AND u.status = 'PENDING'
           AND u.deleted_at IS NULL
    )
    SELECT count(*) FROM firm;
$$;

-- Re-grant for DBs where the runtime roles exist (shared team DB); a
-- fresh DB gets the V16 grants already and this block no-ops.
DO $$
BEGIN
    BEGIN
        GRANT EXECUTE ON FUNCTION tenant_common.platform_ops_approve_firm_verification(uuid)
              TO nexora_app, nexora_migrator;
    EXCEPTION WHEN others THEN
        NULL;
    END;
END $$;
