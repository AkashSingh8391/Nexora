-- =============================================================================
-- V18: Retro-activate PENDING users of already-verified firms.
--
-- Firms verified under V16 (before V17 existed) got
-- firms.verification_status = APPROVED, but their users stayed PENDING — so
-- the firm admin's login kept showing the "Pending" banner even though the
-- firm was verified. V17's function only activates users while performing
-- the PENDING → APPROVED transition itself; it cannot reach those legacy
-- firms (they are no longer PENDING, and a re-verify is a no-op).
--
-- Idempotent + convergent: any PENDING user belonging to an APPROVED firm
-- is activated. No-op on a fresh DB (no APPROVED firms yet) and safe to
-- re-run against the shared team DB (the V13 precedent). PENDING_APPROVAL /
-- REJECTED / SUSPENDED users are untouched — the Firm Admin approval gate
-- keeps running before a member activates.
-- =============================================================================

UPDATE tenant_common.users u
   SET status     = 'ACTIVE',
       updated_at = NOW()
  FROM tenant_common.firms f
 WHERE u.firm_id = f.id
   AND f.verification_status = 'APPROVED'
   AND f.deleted_at IS NULL
   AND u.status = 'PENDING'
   AND u.deleted_at IS NULL;
