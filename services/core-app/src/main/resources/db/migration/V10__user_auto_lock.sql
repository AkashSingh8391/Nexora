-- V10: auto-lock timer (§120: "Users can review active devices, end
-- sessions and set an auto-lock timer").
--
-- Convergence rule (same as V8/V9): both services share one Postgres DB
-- but keep separate flyway history tables, so identity's V10 also applies
-- this. Idempotent ALTER.
ALTER TABLE tenant_common.users
    ADD COLUMN IF NOT EXISTS auto_lock_minutes INTEGER NOT NULL DEFAULT 0;
