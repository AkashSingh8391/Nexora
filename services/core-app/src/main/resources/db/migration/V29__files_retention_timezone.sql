-- V28: retention time zone (document retention, §8)
--
--   1. tenant_common.files retention_timezone
--      IANA time zone ID the retention expiry was ENTERED in (e.g.
--      'Asia/Kolkata', 'Europe/London'). The expiry itself stays an
--      absolute instant (retention_until TIMESTAMPTZ, unchanged) — this
--      column only records the zone the caller used to pick that wall
--      clock, so the UI can re-display and re-interpret the expiry in the
--      same zone. NULL = no zone recorded (pre-V28 rows / server default).
--
--      The delete-refusal logic is untouched: it compares retention_until
--      (an instant) against NOW().
ALTER TABLE tenant_common.files
    ADD COLUMN IF NOT EXISTS retention_timezone VARCHAR(64);
