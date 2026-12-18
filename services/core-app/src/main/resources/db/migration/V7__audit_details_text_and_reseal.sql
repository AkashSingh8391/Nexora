-- V7: core-app side of the hash-chain consistency fix (mirror of identity's V6).
-- Both services share one Postgres DB and one audit table; each service's
-- migration set must converge the schema no matter which boots first:
--   - details JSONB → TEXT (stored bytes must equal the hashed input)
--   - re-seal every chained event_hash from stored values (pgcrypto sha256,
--     recursive from genesis; convergent — a re-run produces the same hashes)
-- All statements are idempotent.

CREATE EXTENSION IF NOT EXISTS pgcrypto;

ALTER TABLE tenant_common.audit_events
    ALTER COLUMN details TYPE TEXT USING details::text;

-- Note: expected_hash stays HEX TEXT in both CTE terms (bytea would not type-match
-- under UNION ALL). Pre-image matches the JVM exactly: the previous hash is the
-- 64-char hex STRING, and digest() takes the UTF-8 bytes of that concatenation.
WITH RECURSIVE seal AS (
    SELECT e.id, e.tenant_id, e.chain_seq,
           '0000000000000000000000000000000000000000000000000000000000000000' AS expected_prev,
           encode(digest(
               convert_to(
                   '0000000000000000000000000000000000000000000000000000000000000000' || '|' ||
                   e.chain_seq::text || '|' || e.action || '|' || e.resource_type || '|' ||
                   COALESCE(e.resource_id::text, '') || '|' || COALESCE(e.actor_user_id::text, '') || '|' ||
                   e.actor_type || '|' || COALESCE(e.details, '') || '|' ||
                   FLOOR(EXTRACT(EPOCH FROM e.occurred_at))::BIGINT::text,
                   'UTF8'),
               'sha256'), 'hex') AS expected_hash
    FROM tenant_common.audit_events e
    WHERE e.chain_seq = 1
    UNION ALL
    SELECT n.id, n.tenant_id, n.chain_seq,
           s.expected_hash,
           encode(digest(
               convert_to(
                   s.expected_hash || '|' ||
                   n.chain_seq::text || '|' || n.action || '|' || n.resource_type || '|' ||
                   COALESCE(n.resource_id::text, '') || '|' || COALESCE(n.actor_user_id::text, '') || '|' ||
                   n.actor_type || '|' || COALESCE(n.details, '') || '|' ||
                   FLOOR(EXTRACT(EPOCH FROM n.occurred_at))::BIGINT::text,
                   'UTF8'),
               'sha256'), 'hex')
    FROM tenant_common.audit_events n
    JOIN seal s ON s.tenant_id = n.tenant_id AND n.chain_seq = s.chain_seq + 1
)
UPDATE tenant_common.audit_events e
SET event_hash = seal.expected_hash,
    previous_hash = seal.expected_prev
FROM seal
WHERE e.id = seal.id;
