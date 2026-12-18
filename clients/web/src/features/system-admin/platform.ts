import axios from 'axios';
import { useAuthStore } from '../auth/store';

/**
 * Platform-operations API (core-app /api/v1/platform). Cross-tenant,
 * metadata-only — the backend enforces the PRD privacy boundary (no firm
 * file/email/chat content). The rows come straight off the V12
 * platform_ops_* views, so every value is real data, not a design sample.
 */
const BASE = '/api/v1/platform';

function get<T>(url: string): Promise<T> {
  return axios
    .get<T>(url, { headers: { Authorization: 'Bearer ' + useAuthStore.getState().accessToken } })
    .then((r) => r.data);
}

export interface PlatformFirm {
  firm_id: string;
  tenant_id: string;
  firm_name: string;
  company_number: string | null;
  city: string | null;
  postcode: string | null;
  country: string | null;
  verification_status: string;
  firm_email: string | null;
  firm_created_at: string;
  member_count: number;
  pending_count: number;
  plan_tier: string | null;
  subscription_status: string | null;
  current_period_end: string | null;
  cancel_at_period_end: boolean | null;
}

export type PendingFirm = Pick<PlatformFirm, 'firm_id' | 'tenant_id' | 'firm_name' | 'firm_email' | 'firm_created_at' | 'verification_status'>;

export interface PlatformMember {
  email: string;
  status: string;
  mfa_enabled: boolean;
  last_login_at: string | null;
  user_created_at: string;
  firm_id: string;
  firm_name: string;
  tenant_id: string;
  role_name: string;
}

export interface PlatformAudit {
  id: string;
  tenant_id: string;
  firm_id: string;
  action: string;
  resource_type: string;
  occurred_at: string;
  firm_name: string | null;
  tenant_name: string | null;
}

export interface PlatformOverview {
  firms: number;
  members: number;
  pending: number;
  activeHolds: number;
  latestAudit: {
    action: string;
    resourceType: string;
    occurredAt: string;
    firm: string;
  } | null;
}

/** Everything the console renders in one bundle (null slices = not loaded). */
export interface PlatformData {
  overview: PlatformOverview | null;
  queue: PendingFirm[] | null;
  firms: PlatformFirm[] | null;
  audit: PlatformAudit[] | null;
}

/** Number of firms transitioned to approved (0 or 1). */
export interface ApproveResult {
  firmId: string;
  approved: number;
}

export const platformApi = {
  overview: () => get<PlatformOverview>(BASE + '/overview'),
  queue: () => get<PendingFirm[]>(BASE + '/queue'),
  firms: (limit = 200) => get<PlatformFirm[]>(BASE + '/firms?limit=' + limit),
  audit: (limit = 50) => get<PlatformAudit[]>(BASE + '/audit?limit=' + limit),
  /** "Approve" the firm: PENDING members → ACTIVE (the firm dashboard
   *  then shows Active instead of Pending). */
  approve: (firmId: string): Promise<ApproveResult> =>
    axios
      .post<ApproveResult>(`${BASE}/firms/${encodeURIComponent(firmId)}/approve`, null, {
        headers: { Authorization: 'Bearer ' + useAuthStore.getState().accessToken },
      })
      .then((r) => r.data),
};
