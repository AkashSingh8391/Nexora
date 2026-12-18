-- V10: auto-lock timer (§120: "set an auto-lock timer") — identity's copy
-- of the shared-DB column. Whichever service boots first applies it; both
-- converge because the statement is idempotent.
ALTER TABLE tenant_common.users
    ADD COLUMN IF NOT EXISTS auto_lock_minutes INTEGER NOT NULL DEFAULT 0;
