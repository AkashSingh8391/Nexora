-- Temporary password onboarding columns for identity-service user entity.
-- Mirrors the core-app migration; safe to run on shared database.
ALTER TABLE tenant_common.users
  ADD COLUMN IF NOT EXISTS must_change_password BOOLEAN DEFAULT false,
  ADD COLUMN IF NOT EXISTS temp_password_hash VARCHAR(255);

COMMENT ON COLUMN tenant_common.users.must_change_password IS 'Dev-only: forces password change after first login with temp password';
COMMENT ON COLUMN tenant_common.users.temp_password_hash IS 'Dev-only: BCrypt hash of the temporary password issued on approval';
