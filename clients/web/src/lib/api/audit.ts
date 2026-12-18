import { get } from './http';

/** Mirrors core-app's AuditController (gated by `user:manage`). */
const BASE = '/api/v1/audit';

/** Mirrors the row shape AuditRecorder.events() returns. */
export interface AuditEventRow {
  id: string;
  action: string;
  resourceType: string;
  resourceId: string | null;
  actorUserId: string | null;
  actorType: string;
  /** JSON-encoded detail payload; parse defensively. */
  details: string | null;
  /** Instant, e.g. "2026-11-18T07:00:00Z". */
  occurredAt: string;
  chainSeq: number;
  previousHash: string;
  eventHash: string | null;
}

export interface ChainVerify {
  ok: boolean;
  events: number;
  /** Chain sequence where the hash chain breaks; null when intact. */
  brokenAtSeq: number | null;
}

export const auditApi = {
  events(limit = 100, action?: string): Promise<AuditEventRow[]> {
    return get<AuditEventRow[]>(`${BASE}/events`, { limit, ...(action ? { action } : {}) });
  },

  verify(): Promise<ChainVerify> {
    return get<ChainVerify>(`${BASE}/verify`);
  },
};
