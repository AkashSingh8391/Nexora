import { authClient } from './authClient';

/**
 * Client Management module API (core-app `/api/v1/clients`).
 *
 * One typed client per endpoint group. All calls ride the shared
 * `authClient` (Bearer token + 401 auto-refresh, § session handling).
 *
 * NOTE: this module manages firm CLIENTS (`tenant_common.clients`,
 * V21/V22) — a separate data source from the legacy client-file tree
 * (`/api/v1/client-files`). The old "Add client = invite a team member"
 * flow in `team.ts` (team/members + client-role invite email) is kept
 * for the Team feature; creating a client record now goes through this
 * module.
 */

const BASE = '/api/v1/clients';
const FILES_BASE = '/api/v1/client-files';

// ── Enums & label mapping ───────────────────────────────────────────────────
// Backend accepts exactly these (ClientService validation + CreateClientRequest
// @Pattern). The legacy AddClientModal showed marketing labels ("Limited
// company (Ltd)" etc.) — map them to the enum values here.

export type ClientType = 'LIMITED_COMPANY' | 'SOLE_TRADER' | 'PARTNERSHIP';
export type ClientStatus = 'ACTIVE' | 'INACTIVE';
export type ClientState = ClientStatus | 'ARCHIVED';

export const CLIENT_TYPES: readonly ClientType[] = [
  'LIMITED_COMPANY',
  'SOLE_TRADER',
  'PARTNERSHIP',
] as const;

/** Human display names for the enum values (list / detail / filter UI). */
export function clientTypeLabel(t: string | null | undefined): string {
  switch ((t || '').toUpperCase()) {
    case 'LIMITED_COMPANY':
      return 'Limited company';
    case 'SOLE_TRADER':
      return 'Sole trader';
    case 'PARTNERSHIP':
      return 'Partnership';
    // Legacy types carried over from the pre-V21 client_parties table.
    // Read-only: new records use the three PRD types above, but existing
    // clients with these values must still render a proper label.
    case 'INDIVIDUAL':
      return 'Individual';
    case 'TRADER':
      return 'Trader';
    default:
      return t || '—';
  }
}

// ── DTOs (mirror core-app ClientDto.kt / ClientFileDto.kt) ─────────────────

export interface ClientAddress {
  addressLine1: string | null;
  city: string | null;
  postcode: string | null;
  country: string | null;
}

export interface Client {
  id: string;
  name: string;
  /** PRD types or a legacy type (INDIVIDUAL / TRADER) on old records. */
  clientType: ClientType | string;
  emails: string[];
  phone: string | null;
  address: ClientAddress | null;
  /** ACTIVE | INACTIVE | ARCHIVED. */
  status: ClientState;
  /** Firm-managed free-text note (editable in the profile). */
  notes?: string | null;
  /** Dedicated client file (matterRef=DEFAULT), auto-created with the client. */
  clientFileId: string | null;
  /** System-generated: when the client record was created. */
  createdAt: string;
  /** System-generated: when the record was last modified. */
  updatedAt: string;
  /** System-generated: the acting user id that created the record. */
  createdBy?: string | null;
}

export interface PaginationMeta {
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
  hasNext: boolean;
  hasPrevious: boolean;
}

export interface ClientListResponse {
  clients: Client[];
  pagination: PaginationMeta;
}

export interface CreateClientPayload {
  name: string;
  clientType: ClientType;
  /** 1–10 valid emails. */
  emails: string[];
  phone?: string | null;
  addressLine1?: string | null;
  city?: string | null;
  /** `^[A-Z0-9 ]{1,20}$`. */
  postcode?: string | null;
  /** 2-letter ISO country code, default 'GB'. */
  country?: string | null;
  /** Firm-managed free-text note (max 255 chars). */
  notes?: string | null;
}

export interface UpdateClientPayload {
  name?: string | null;
  clientType?: ClientType | null;
  emails?: string[] | null;
  phone?: string | null;
  addressLine1?: string | null;
  city?: string | null;
  postcode?: string | null;
  country?: string | null;
  /** Omitted (undefined) preserves the existing notes; '' clears them. */
  notes?: string | null;
}

export interface ClientListQuery {
  search?: string;
  status?: ClientState;
  type?: ClientType;
  /** true = list ARCHIVED clients (default listings exclude them). */
  archived?: boolean;
  page?: number;
  size?: number;
  sortBy?: 'name' | 'createdAt' | 'updatedAt' | 'clientType';
  sortDirection?: 'ASC' | 'DESC';
}

export function buildQuery(q: ClientListQuery): string {
  const p = new URLSearchParams();
  if (q.search) p.set('search', q.search);
  if (q.status) p.set('status', q.status);
  if (q.type) p.set('type', q.type);
  if (q.archived) p.set('archived', 'true');
  if (q.page) p.set('page', String(q.page));
  if (q.size) p.set('size', String(q.size));
  if (q.sortBy) p.set('sortBy', q.sortBy);
  if (q.sortDirection) p.set('sortDirection', q.sortDirection);
  const s = p.toString();
  return s ? `?${s}` : '';
}

export interface ClientFile {
  id: string;
  clientId: string;
  matterRef: string | null;
  name: string;
  description: string | null;
  classification: string | null;
  tags: string[];
  createdAt: string;
  folders?: Array<{
    id: string;
    name: string;
    parentId: string | null;
    path: string;
    sortOrder: number;
  }>;
}

export interface ChangeClientStatusPayload {
  status: ClientStatus;
}

export interface ClientLifecycleResponse {
  id: string;
  name: string;
  status: ClientState;
  archived: boolean;
  updatedAt: string;
}

export interface AssignClientPayload {
  userId: string;
}

export interface ClientAssignment {
  id: string;
  clientId: string;
  userId: string;
  userName: string;
  role: string;
  clientFileId: string;
  permission: string;
  assignedAt: string;
}

export interface MyClient {
  clientId: string;
  name: string;
  status: string;
  /** 'direct' = Phase-6 assignment grant; 'work_group' = §406 membership. */
  permission: string;
}

export interface ClientActivityItem {
  id: string;
  /** Raw audit action, e.g. `client.created`. */
  action: string;
  /** Spec display name, e.g. `CLIENT_CREATED`. */
  actionName: string;
  actorUserId: string | null;
  actorName: string | null;
  occurredAt: string;
  chainSeq: number | null;
  eventHash: string | null;
  details: Record<string, unknown>;
}

export interface ClientActivitiesResponse {
  clientId: string;
  activities: ClientActivityItem[];
  pagination: PaginationMeta;
}

// ── API ──────────────────────────────────────────────────────────────────────

async function get<T>(url: string): Promise<T> {
  const r = await authClient.get<T>(url);
  return r.data;
}

async function post<T>(url: string, body?: unknown): Promise<T> {
  const r = await authClient.post<T>(url, body ?? {});
  return r.data;
}

async function patch<T>(url: string, body?: unknown): Promise<T> {
  const r = await authClient.patch<T>(url, body ?? {});
  return r.data;
}

async function put<T>(url: string, body?: unknown): Promise<T> {
  const r = await authClient.put<T>(url, body ?? {});
  return r.data;
}

async function del(url: string): Promise<void> {
  await authClient.delete(url);
}

/**
 * Firm client names for admin-facing access-management UIs (Staff Access
 * "Select client"). Gated on `clients:read` — held by FIRM_ADMIN and every
 * other admin-tier role, so this surface is reachable wherever a staff-
 * management screen is reachable.
 */
export function clientsList(page = 0, size = 200): Promise<ClientListResponse> {
  return get<ClientListResponse>(`${BASE}${buildQuery({ page, size, sortBy: 'name', sortDirection: 'ASC' })}`);
}

export const clientsApi = {
  // CRUD
  create: (payload: CreateClientPayload) => post<Client>(BASE, payload),
  list: (query: ClientListQuery = {}) => get<ClientListResponse>(`${BASE}${buildQuery(query)}`),
  get: (clientId: string) => get<Client>(`${BASE}/${clientId}`),
  update: (clientId: string, payload: UpdateClientPayload) => put<Client>(`${BASE}/${clientId}`, payload),

  // Status / lifecycle
  changeStatus: (clientId: string, status: ClientStatus) =>
    patch<ClientLifecycleResponse>(`${BASE}/${clientId}/status`, { status } satisfies ChangeClientStatusPayload),
  archive: (clientId: string) => post<ClientLifecycleResponse>(`${BASE}/${clientId}/archive`),
  restore: (clientId: string) => post<ClientLifecycleResponse>(`${BASE}/${clientId}/restore`),

  // Dedicated client file
  dedicatedFile: (clientId: string) => get<ClientFile>(`${BASE}/${clientId}/file`),
  fileById: (clientFileId: string) => get<ClientFile>(`${FILES_BASE}/${clientFileId}`),

  // Assignments
  assign: (clientId: string, payload: AssignClientPayload) =>
    post<ClientAssignment>(`${BASE}/${clientId}/assignments`, payload),
  assignments: (clientId: string) => get<ClientAssignment[]>(`${BASE}/${clientId}/assignments`),
  unassign: (clientId: string, userId: string) =>
    del(`${BASE}/${clientId}/assignments/${userId}`),
  myClients: () => get<MyClient[]>(`${BASE}/my-clients`),

  // Audit history
  activities: (
    clientId: string,
    q: { page?: number; size?: number; order?: 'ASC' | 'DESC'; action?: string } = {},
  ) => {
    const p = new URLSearchParams();
    if (q.page) p.set('page', String(q.page));
    if (q.size) p.set('size', String(q.size));
    if (q.order) p.set('order', q.order);
    if (q.action) p.set('action', q.action);
    const s = p.toString();
    return get<ClientActivitiesResponse>(`${BASE}/${clientId}/activities${s ? `?${s}` : ''}`);
  },
};
