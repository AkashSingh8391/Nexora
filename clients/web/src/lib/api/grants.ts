import { del, get, post, put } from './http';

/**
 * Mirrors core-app's ClientFileGrantController (`/api/v1/grants`, gated by
 * `user:manage`). A grant hands a user object-level access to a single
 * client file; `effective` merges direct grants + work-group membership so
 * the UI can show "everything this user can see".
 */
const BASE = '/api/v1/grants';

/** A row as returned by the direct-grants list (GET /user/{userId}). */
export interface Grant {
  id: string;
  userId: string;
  clientFileId: string;
  permission: string;
  grantedAt: string;
  /** ISO timestamp or null (grant never auto-expires when null). */
  expiresAt: string | null;
}

/**
 * A merged access row as returned by the effective view (GET /effective).
 * `type` is `direct` or `work_group`; `source` is a human label
 * ("Direct grant" / the work-group name).
 */
export interface EffectiveGrant {
  type: 'direct' | 'work_group';
  clientFileId: string;
  permission: string;
  grantedAt: string;
  source: string;
}

/** Body for POST /grants (mirror of GrantRequest). */
export interface GrantInput {
  userId: string;
  clientFileId: string;
  permission?: string;
  expiresAt?: string | null;
}

export const grantApi = {
  /** Direct grants for one user (Firm Admin view). */
  listForUser: (userId: string) => get<Grant[]>(`${BASE}/user/${userId}`),

  /** Create a direct grant (returns the new grant row). */
  grant: (input: GrantInput) =>
    post<Grant>(BASE, { ...input, permission: input.permission ?? 'read' }),

  /** Merged direct + work-group access for one user. */
  effective: (userId: string) => get<EffectiveGrant[]>(`${BASE}/effective`, { userId }),

  /** Revoke a grant (204 No Content on success). */
  revoke: (grantId: string) => del<void>(`${BASE}/${grantId}`),

  /**
   * Idempotent setter for a user's DIRECT permission level on a client file.
   * `permission` is the effective level the toggles collapse to:
   * 'write' (Read+Write on) | 'read' (Read only) | 'none' (revoke).
   * Updates the live grant in place; seals a `client_file.grant_updated`
   * audit event on every change. Work-group grants are untouched.
   */
  setPermission: (userId: string, clientFileId: string, permission: 'read' | 'write' | 'none') =>
    put<{ userId: string; clientFileId: string; permission: string; grantId: string | null }>(
      `${BASE}/user/${userId}/client-file/${clientFileId}/permission`,
      { permission },
    ),
};
