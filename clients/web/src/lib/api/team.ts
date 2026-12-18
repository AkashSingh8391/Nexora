import axios from 'axios';
import { useAuthStore } from '../../features/auth/store';

/**
 * core-app team + invitation endpoints.
 * Public invitation endpoints (validate/accept) do NOT carry a Bearer token.
 */
const BASE = '/api/v1/team';
const INVITATION_BASE = '/api/v1/invitation';

/** Mirrors core-app's MemberResponse. */
export interface Member {
  id: string;
  email: string;
  firstName: string | null;
  lastName: string | null;
  /** PENDING (email to verify) | ACTIVE | SUSPENDED. */
  status: string;
  roleId: string | null;
  roleName: string | null;
  lastLoginAt: string | null;
  /** false = invited, still needs a password hand-off. */
  hasPassword: boolean;
}

/** Mirrors core-app's RoleResponse. */
export interface TeamRole {
  id: string;
  name: string;
  description: string | null;
  /** Raw permission strings; `['*']` = full access. */
  permissions: string[];
  isSystem: boolean;
}

export interface RejectMemberPayload {
  reason?: string;
}

export interface AddMemberPayload {
  email: string;
  roleId: string;
  firstName?: string;
  lastName?: string;
  /** Client business type — shown in the invitation email. */
  businessType?: string;
}

export interface CreateRolePayload {
  name: string;
  description?: string;
  permissions: string[];
}

// ── Invitation DTOs ──────────────────────────────────────────────────────

export interface ValidateInvitationResponse {
  valid: boolean;
  email: string | null;
  firmName: string | null;
  roleName: string | null;
  staffName: string | null;
  expiresAt: string | null;
  message: string | null;
}

export interface AcceptInvitationRequest {
  token: string;
  password: string;
  firstName?: string;
  lastName?: string;
}

export interface AcceptInvitationResponse {
  success: boolean;
  message: string;
  email?: string;
  emailVerified: boolean;
}

// ── HTTP helpers ─────────────────────────────────────────────────────────

function bearer(): string {
  return useAuthStore.getState().accessToken ?? '';
}

async function post<T>(url: string, body?: unknown): Promise<T> {
  const { data } = await axios.post<T>(url, body ?? {}, { headers: { Authorization: `Bearer ${bearer()}` } });
  return data;
}

async function postPublic<T>(url: string, body: unknown): Promise<T> {
  const { data } = await axios.post<T>(url, body);
  return data;
}

async function put<T>(url: string, body: unknown): Promise<T> {
  const { data } = await axios.put<T>(url, body, { headers: { Authorization: `Bearer ${bearer()}` } });
  return data;
}

async function get<T>(url: string): Promise<T> {
  const { data } = await axios.get<T>(url, { headers: { Authorization: `Bearer ${bearer()}` } });
  return data;
}

// ── Team API (authenticated) ─────────────────────────────────────────────

export const teamApi = {
  members: () => get<Member[]>(`${BASE}/members`),
  addMember: (payload: AddMemberPayload) => post<Member>(`${BASE}/members`, payload),
  assignRole: (userId: string, roleId: string) =>
    put<Member>(`${BASE}/members/${userId}/role`, { roleId }),
  approveMember: (userId: string) => post<Member>(`${BASE}/members/${userId}/approve`),
  rejectMember: (userId: string, reason?: string) =>
    post<void>(`${BASE}/members/${userId}/reject`, { reason }),
  deactivateMember: (userId: string, reason?: string) =>
    post<void>(`${BASE}/members/${userId}/deactivate`, { reason }),
  reactivateMember: (userId: string) =>
    post<void>(`${BASE}/members/${userId}/reinstate`),
  roles: () => get<TeamRole[]>(`${BASE}/roles`),
  createRole: (payload: CreateRolePayload) => post<TeamRole>(`${BASE}/roles`, payload),
};

// ── Invitation API (public, no auth) ─────────────────────────────────────

export const invitationApi = {
  validate: (token: string) =>
    postPublic<ValidateInvitationResponse>(`${INVITATION_BASE}/validate`, { token }),

  accept: (payload: AcceptInvitationRequest) =>
    postPublic<AcceptInvitationResponse>(`${INVITATION_BASE}/accept`, payload),

  sendVerificationCode: (email: string) =>
    postPublic<{ masked: string; expiresIn: string }>(`${INVITATION_BASE}/send-verification`, { email }),

  verifyEmailCode: (payload: { email: string; code: string }) =>
    postPublic<{ status: string; emailVerified: string }>(`${INVITATION_BASE}/verify-email`, payload),
};

