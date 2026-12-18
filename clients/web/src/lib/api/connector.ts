import { get, post } from './http';
import type { ClientFile } from './clients';

/**
 * Sprint 5 — connector-service staff facade (the "Connectors & Capture
 * Engine" §6 + the F5 bulk channel §6.7–6.8).
 *
 * The dev proxy routes the connector endpoints at
 * `/api/v1/staff/connectors` and `/api/v1/staff/bulk-imports` to
 * connector-service (:8086, CONNECTOR_WEB_PORT) — a more specific rule
 * than the capture-service `/api/v1/staff` rule (review queue etc.,
 * :8085), so no path is served by the wrong service.
 *
 * The Bearer token comes from the same auth store as every other
 * client; the connector-service's JwtContextFilter reads
 * `tid`/`fid`/`sub` exactly like core-app's — no tenant headers are
 * ever sent or read.
 */
const BASE = '/api/v1/staff';

/** The supported-source listing (GET /connectors). */
export interface SupportedSources {
  sourceTypes: string[];
  captureAllowed: boolean;
  connect: string;
  note: string;
}

/** One row of the firm's connection status view (GET /connectors/status). */
export interface ConnectionStatus {
  automatic?: { clientFileId: string | null; folders: string[]; lastRun: string | null; failed: boolean } | null;
  connectionId: string;
  sourceType: string;
  sourceName: string | null;
  /** CONNECTED | DISCONNECTED | ERROR — ERROR = last probe failed. */
  status: string;
  scope: Record<string, unknown> | null;
  lastSyncedAt: string | null;
  lastError: string | null;
  createdAt: string;
}

/** The outcome of a single-source probe (POST /connectors/{type}/probe). */
export interface ProbeResult {
  connectionId: string;
  sourceType: string;
  status: string;
  lastSyncedAt: string | null;
  lastError: string | null;
}

/** The F5 reconciliation report (GET /bulk-imports/{runId}). */
export interface BulkReport {
  importId: string;
  sourceName: string | null;
  /** BULK (a ZIP upload) or CONNECTOR_BACKFILL (a source pull). */
  sourceKind: string;
  /** RUNNING | COMPLETED | FAILED. */
  status: string;
  total: number;
  captured: number;
  skipped: number;
  failed: number;
  pending: number;
  noPendingItems: boolean;
  /** §8: the run's captured documents already placed by the pipeline. */
  filed: number;
  /** §8: the run's captured documents still open in the review queue. */
  pendingReview: number;
  /** §8: the run's captured documents whose OCR extraction completed
   *  (SUCCESS / PARTIAL). Optional on old fixtures; the live API always
   *  returns it. */
  ocrCompleted?: number;
  /** §8: the run's captured documents the pipeline classified. */
  classificationCompleted?: number;
  /** §8: the run's unsupported members the bulk layer terminal-skipped
   *  (a bare .zip container, an .exe, …). */
  unsupported?: number;
  /** §8: timestamps — when the run started (first claim) and finished. */
  startedAt: string | null;
  createdAt: string | null;
  completedAt: string | null;
  lastError: string | null;
  failedItems: Array<{ item: string; reason: string | null; attempts: number }>;
  skippedItems: Array<{ item: string; reason: string | null }>;
}

/** The outcome of a backfill / import / resume (the wrapped POST shape). */
export interface DriveOutcome {
  importId: string;
  report: BulkReport;
  newDocuments: number;
}

/** The connect payload (POST /connectors/connect). */
export interface ConnectPayload {
  sourceType: string;
  sourceName?: string | null;
  /** The consented scope envelope (root / since / fileTypes / …). */
  scope?: Record<string, unknown> | null;
  /**
   * The provider credential, sealed server-side. For a SaaS provider this
   * is the JSON token envelope (accessToken / providerTenant / …); for
   * local_folder it is null (a hosted folder needs no credential).
   */
  credential?: string | null;
}

export const connectorApi = {
  authorize: (provider: string) => post<{url:string}>(BASE + '/connectors/' + encodeURIComponent(provider) + '/authorize'),
  finishAuthorization: (code:string, state:string) => post<{status:string}>(BASE + '/connectors/oauth/complete',{code,state}),
  /** The source types this deployment can serve (§6.5 "single plug-in
   *  interface" — the registry's list). */
  supported: (): Promise<SupportedSources> => get<SupportedSources>(`${BASE}/connectors`),

  /** The firm's live connections + their status (§"Connection status"). */
  status: (): Promise<ConnectionStatus[]> => get<ConnectionStatus[]>(`${BASE}/connectors/status`),

  /** Connect / reconnect / re-scope one source (a terminal probe refusal
   *  is a 409, a sealing-key misconfiguration is a 503). */
  connect: (body: ConnectPayload): Promise<{ connectionId: string; sourceType: string; reconnected: boolean; status: string }> =>
    post(`${BASE}/connectors/connect`, body),

  /** Re-probe one connected source now (§6.5 status refresh). */
  probe: (sourceType: string): Promise<ProbeResult> => post(`${BASE}/connectors/${sourceType}/probe`),

  /** Revoke consent: the credential is wiped, not flagged. */
  disconnect: (sourceType: string): Promise<{ sourceType: string; disconnected: boolean; status: string }> =>
    post(`${BASE}/connectors/${sourceType}/disconnect`),

  /** §6.6 "client files from the source's contact list before document
   *  backfill begins" (Xero; a clean `clientsCreated: 0` for file-only
   *  sources). */
  provisionClients: (sourceType: string): Promise<{ sourceType: string; clientsCreated: number }> =>
    post(`${BASE}/connectors/${sourceType}/provision-clients`),

  /** §6.4 the standard connector-event poll (Xero invoice status at
   *  minimum); `since` is epoch millis, null = full history. */
  pollEvents: (sourceType: string, since?: number | null): Promise<{ sourceType: string; newEvents: number }> =>
    post(`${BASE}/connectors/${sourceType}/poll-events`, { since }),

  /** §6.7 pull a CONNECTED source's files into a client file. */
  sources: (sourceType: string) => get<Array<{path:string; count:number}>>(BASE + "/connectors/" + encodeURIComponent(sourceType) + "/sources"),

  stopCapture: (sourceType: string) => post<{stopped:boolean}>(`${BASE}/connectors/${sourceType}/stop-capture`, {}),
  /** V7 matching-driven backfill: [clientFileId] is OPTIONAL. When null the
   *  imported items are captured unassigned (general inbox) and the capture
   *  pipeline's matching + confidence evaluation files each document on its
   *  own; when set, the manual destination lane (unchanged behaviour). */
  backfill: (sourceType: string, clientFileId: string | null, folders?: string[], automatic = false): Promise<DriveOutcome> =>
    post(`${BASE}/connectors/${sourceType}/backfill`, {
      ...(clientFileId ? { clientFileId } : {}),
      ...(automatic ? { automatic } : {}),
      ...(folders ? { folders } : {}),
    }),

  /** F5 §6.8: stage + drive one uploaded ZIP. [clientFileId] is OPTIONAL
   *  (the V7 matching-driven lane): when null the archive is captured
   *  unassigned into the firm's general inbox and the pipeline's matching
   *  + confidence evaluation files each document on its own; when set,
   *  every captured item lands in that client file (the manual lane). */
  importZip: async (file: File | Blob, clientFileId: string | null, sourceName?: string): Promise<DriveOutcome> => {
    const fd = new FormData();
    if (file.size > 8 * 1024 * 1024) {
      const hashes: string[] = [];
      const chunks: Blob[] = [];
      const size = 8 * 1024 * 1024;
      for (let offset = 0; offset < file.size; offset += size) {
        const chunk = file.slice(offset, offset + size);
        chunks.push(chunk);
        const digest = await crypto.subtle.digest('SHA-256', await chunk.arrayBuffer());
        hashes.push(Array.from(new Uint8Array(digest), n => n.toString(16).padStart(2, '0')).join(''));
      }
      const manifest = { clientFileId, sourceName, hashes };
      const missing = await post<number[]>(`${BASE}/bulk-imports/missing`, manifest);
      for (const index of missing) {
        const part = new FormData();
        part.append('file', chunks[index]!);
        part.append('hash', hashes[index]!);
        if (clientFileId) part.append('clientFileId', clientFileId);
        await post(`${BASE}/bulk-imports/part`, part);
      }
      return post<DriveOutcome>(`${BASE}/bulk-imports/finish`, manifest);
    }
    fd.append('file', file);
    if (clientFileId) fd.append('clientFileId', clientFileId);
    if (sourceName) fd.append('sourceName', sourceName);
    return post<DriveOutcome>(`${BASE}/bulk-imports`, fd);
  },

  /** Re-drive a run's claimable items (crash recovery, §6.6 "resumable
   *  and retryable"). */
  resume: (runId: string): Promise<DriveOutcome> => post(`${BASE}/bulk-imports/${runId}/resume`),

  /** The run's reconciliation report (§6.8 "list pending-review and
   *  failed items in a report"). */
  report: (runId: string): Promise<BulkReport> => get(`${BASE}/bulk-imports/${runId}`),
};

/** The backfill destination — a live client file of the firm. */
export type BackfillDestination = ClientFile;
