/**
 * Sprint 3 — Smart Drive API surface (core-app).
 *
 * Client-file documents, folder tree, share links, versions, recycle bin,
 * and retention. Multipart upload + byte downloads go through `authClient`
 * (raw axios) so the Bearer interceptor applies; the public share-link
 * resolver is tenant-less (no token).
 */
import axios from 'axios';
import { authClient } from './authClient';
import type { ClientFile } from './clients';

// GET /client-files → the firm's client files (each with a matterRef + name).

const CF = '/api/v1/client-files';

// ── Types (mirror the core-app DTOs) ─────────────────────────────────────────

export interface DocumentResponse {
  id: string;
  clientFileId: string;
  folderId: string | null;
  filename: string;
  originalName: string;
  mimeType: string | null;
  sizeBytes: number;
  sha256: string | null;
  version: number;
  isLatest: boolean;
  uploadedBy: string | null;
  uploadedAt: string;
  deletedAt: string | null;
  retentionUntil: string | null;
  /** IANA zone the retention expiry was entered in (null when none). */
  retentionTimezone: string | null;
  /** Drive v2 (V28): REQUESTED|RECEIVED|SIGNED|LOCKED|PAID|ARCHIVED. */
  status?: string;
  /** Drive v2 (V28): Star/Favourites flag. */
  starred?: boolean;
}

/** The document status strip (§7.2). */
export type DocumentStatus = 'REQUESTED' | 'RECEIVED' | 'SIGNED' | 'LOCKED' | 'PAID' | 'ARCHIVED';
export const DOCUMENT_STATUSES: DocumentStatus[] = ['REQUESTED', 'RECEIVED', 'SIGNED', 'LOCKED', 'PAID', 'ARCHIVED'];

export interface DocumentVersionResponse {
  version: number;
  filename: string;
  sizeBytes: number;
  sha256: string | null;
  uploadedBy: string | null;
  uploadedAt: string;
  changeNote: string | null;
}

/** One soft-deleted document in the firm-level recycle bin. */
export interface RecycleBinItem {
  documentId: string;
  clientFileId: string;
  originalName: string;
  mimeType: string | null;
  sizeBytes: number;
  version: number;
  deletedAt: string;
  clientName: string | null;
  clientFileName: string | null;
  deletedByName: string;
  retentionUntil: string | null;
}

/** Paged + sorted slice of the firm recycle bin. */
export interface RecycleBinPage {
  items: RecycleBinItem[];
  totalElements: number;
  page: number;
  size: number;
  totalPages: number;
  hasNext: boolean;
  hasPrevious: boolean;
}

/** Outcome of a firm-level "purge all". Skipped items are never deleted. */
export interface PurgeAllResponse {
  purged: number;
  skippedRetention: number;
  skippedNoWriteAccess: number;
  skippedRecoveryWindow: number;
}

/** Outcome of a firm-level "restore all" (Figma "Restore all" head action).
 *  Skipped items are never forced (same retention / write-grant rules). */
export interface RestoreAllResponse {
  restored: number;
  skippedRetention: number;
  skippedNoWriteAccess: number;
}

/**
 * One media document in the firm-wide Videos / Photos / Audio listing. It
 * re-uses the SAME `files` row Smart Drive lists (never a duplicate record)
 * and carries the client-file + folder context for the deep link.
 */
export interface MediaDocument {
  documentId: string;
  clientFileId: string;
  clientFileName: string | null;
  folderPath: string | null;
  originalName: string;
  mimeType: string | null;
  sizeBytes: number;
  version: number;
  uploadedAt: string;
}

export interface FolderResponse {
  id: string;
  name: string;
  parentId: string | null;
  path: string;
  sortOrder: number;
  folderKind?: 'CUSTOM' | 'FINANCIAL_YEAR' | 'CATEGORY' | string;
  financialYearStart?: number | null;
  categoryKey?: string | null;
}

export interface DocumentCategoryResponse { key: string; name: string; sortOrder: number }

export interface ShareLinkResponse {
  id: string;
  clientFileId: string;
  documentId: string | null;
  token: string;
  url: string;
  access: string;
  expiresAt: string | null;
  hasPassword: boolean;
  maxDownloads: number | null;
  downloadCount: number;
  createdBy: string | null;
  createdAt: string;
  revoked: boolean;
  /** Drive v2 (V28): 'DOCUMENT' (legacy) or 'FOLDER'. */
  scope?: string | null;
  /** Drive v2 (V28): the shared folder (FOLDER scope only). */
  folderId?: string | null;
  /** Drive v2 (V28): per-link watermark override; null = inherit firm setting. */
  watermark?: boolean | null;
}

/** Drive v2 (V28): bulk op result — how many were affected + which were skipped. */
export interface BulkResult {
  affected: number;
  skipped: string[];
}

/** Drive v2 (V28): deletion/disposal certificate (§8). */
export interface DeletionCertificate {
  documentId: string;
  originalName: string;
  sha256: string | null;
  sizeBytes: number;
  purgedAt: string;
  storageObjectsPurged: number;
  certificateId: string;
}

/** Drive v2 (V28): used / quota for the dashboard storage panel (§5). */
export interface StorageUsage {
  usedBytes: number;
  documentCount: number;
  quotaBytes: number;
}

/** Drive v2 (V28): firm-level drive + sharing settings. */
export interface FirmSettings {
  recycleBinRecoveryDays: number;
  shareWatermarkEnabled: boolean;
  shareLinkMaxExpiryDays: number | null;
  storageQuotaBytes: number;
}

export interface ShareLinkAccessLog {
  id: string;
  externalLabel: string | null;
  isPreviewBot: boolean;
  accessKind: string;
  downloadCount: number;
  accessedAt: string;
}

export interface DocumentUploadResponse {
  documentId: string;
  /** Present for client-file (Mode B) uploads; `null` for a General Inbox
   *  Tray (Mode A) upload — the document is firm storage with no
   *  pre-assigned client file. */
  clientFileId: string | null;
  originalName: string;
  filename: string;
  mimeType: string | null;
  sizeBytes: number;
  sha256: string;
  storageBackend: string;
  version: number;
  uploadedAt: string;
  /**
   * Sprint 4 — document capture-workflow status for this upload
   * (PENDING / CAPTURED / FAILED). Optional: pre-Sprint-4 responses and the
   * document listing don't carry it, so the UI renders it only when present
   * (unknown values fall back to a neutral badge).
   */
  captureStatus?: string;
}

/** Result of a document duplicate/copy (POST .../duplicate). */
export interface DuplicateDocumentResponse {
  newDocumentId: string;
  originalName: string;
  version: number;
}

// ── In-app preview (Week 3 FR-05) ───────────────────────────────────────────

export type PreviewType = 'pdf' | 'image' | 'docx' | 'xlsx' | 'pptx' | 'video' | 'audio' | 'unsupported';

export interface DocumentPreviewMeta {
  uploadedByName?: string | null;
  id: string;
  originalName: string;
  mimeType: string | null;
  sizeBytes: number;
  sha256: string | null;
  version: number;
  previewType: PreviewType;
  retentionUntil: string | null;
  retentionClass: string | null;
  /** IANA zone the retention expiry was entered in (null when none). */
  retentionTimezone: string | null;
}

export interface DocumentActivityItem {
  action: string;
  actorName: string | null;
  occurredAt: string;
  details: Record<string, unknown>;
}

/** The capture pipeline's OCR state for one document. PENDING → PROCESSING →
 *  COMPLETED | FAILED (the UI polls this after an upload). */
export type OcrStatus = 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED';

export interface OcrExtractionPage {
  page: number;
  method: string | null;
  confidence: number | null;
  text: string | null;
  error: string | null;
}

export interface OcrExtractionResponse {
  documentId: string;
  version: number;
  status: OcrStatus;
  /** Pipeline raw extraction status (SUCCESS | PARTIAL | FAILED), when a
   *  result row exists. */
  ocrStatus: string | null;
  lastError: string | null;
  totalPages: number | null;
  failedPages: number | null;
  avgConfidence: number | null;
  methodCounts: Record<string, number> | null;
  combinedText: string | null;
  pages: OcrExtractionPage[] | null;
  extractedAt: string | null;
  enqueuedAt: string | null;
}

/** The PRD §10 matching + review read surface for one General Inbox document.
 *  Every field is REAL capture-pipeline state (read-only joins over the
 *  `tenant_common` pipeline tables). A null block = no pipeline stage has
 *  written a row for this document yet (PENDING) — never mock data. */
export interface InboxMatchingInfo {
  matchingStatus: string | null;
  classificationStatus: string | null;
  documentType: string | null;
  category: string | null;
  /** The classifier's own confidence (0..1). */
  classificationConfidence: number | null;
  /** The matcher's own confidence (0..1) — the two are never blended. */
  matchingConfidence: number | null;
  suggestedClientId: string | null;
  suggestedClientName: string | null;
  /** AUTO_PROCESS | REVIEW_REQUIRED | UNMATCHED | AMBIGUOUS | PROCESSING_FAILED. */
  confidenceDecision: string | null;
  /** The evaluator's explainable reasons (§3 "why a client was suggested/rejected"). */
  explanation: string[];
  /** The extracted entities the matching ran on. */
  extracted: ExtractedMatchingEvidence | null;
  /** document_review_queue.status (PENDING | APPROVED | CORRECTED | REJECTED). */
  reviewStatus: string | null;
  /** The review-required reason (the decision + gate reasons snapshot). */
  reviewReason: string | null;
  assignedClientId: string | null;
  assignedClientName: string | null;
  /** The FINAL assigned client (filing record's, else the review decision's). */
  finalClientId: string | null;
  finalClientName: string | null;
  /** The final placement location (e.g. "FY 2024/25/Source Financial Records"). */
  finalLocation: string | null;
  /** document_filing.status (PENDING | FILING | FILIED | FAILED | EXCEPTION). */
  filingStatus: string | null;
}

/** The extracted entities available for client matching (§3 dimensions). */
export interface ExtractedMatchingEvidence {
  companyName: string | null;
  clientName: string | null;
  companyRegistrationNumber: string | null;
  clientReferenceNumber: string | null;
  postcodes: string[];
  emails: string[];
}

/** General Inbox document (Mode A): like a document row, but
 *  `clientFileId` is null until the pipeline files it into a client file.
 *  `matching` is the §10 read surface (null while the pipeline has not
 *  produced any row for the document yet). */
export interface InboxDocumentResponse extends Omit<DocumentResponse, 'clientFileId'> {
  clientFileId: string | null;
  matching: InboxMatchingInfo | null;
}

/** URL of a document's in-app preview stream (inline Content-Disposition). */
function previewUrl(clientFileId: string, documentId: string, version?: number): string {
  const base = `${CF}/${clientFileId}/documents/${documentId}`;
  if (version == null) return `${base}/preview/stream`;
  return `${base}/versions/${version}/preview`;
}

// ── Documents ────────────────────────────────────────────────────────────────

export const filesApi = {
  // The firm's client files (each has a matterRef + name) — the drive's left rail.
  clientFiles: () =>
    authClient.get<ClientFile[]>(CF).then((r) => r.data),

  // ── Preview (FR-05) ──────────────────────────────────────────────────────
  /** Document metadata + which viewer to open; audits document.previewed. */
  previewMeta: (clientFileId: string, documentId: string) =>
    authClient.get<DocumentPreviewMeta>(`${CF}/${clientFileId}/documents/${documentId}/preview`).then((r) => r.data),

  /** Fetch the document bytes for the in-app viewer (pdf/image iframe, docx/xlsx parsing). */
  previewBlob: (clientFileId: string, documentId: string, version?: number) =>
    authClient
      .get(previewUrl(clientFileId, documentId, version), { responseType: 'blob' })
      .then((r) => r.data as Blob),

  /**
   * Fetch + parse in the browser. Returns the artifact the viewer renders:
   * docx → HTML string, xlsx → workbook JSON. Re-uses the authed axios
   * client (Bearer interceptor + 401 refresh) so no token juggling here.
   */
  async previewDocx(clientFileId: string, documentId: string, version?: number): Promise<string> {
    const blob = await this.previewBlob(clientFileId, documentId, version);
    const mammoth = (await import('mammoth')).default;
    return mammoth.convertToHtml({ arrayBuffer: await blob.arrayBuffer() }).then((r) => r.value as string);
  },

  async previewXlsx(clientFileId: string, documentId: string, version?: number) {
    const blob = await this.previewBlob(clientFileId, documentId, version);
    const XLSX = await import('xlsx');
    const wb = XLSX.read(await blob.arrayBuffer(), { type: 'array', cellDates: true });
    // Sheet → A1 grid (JSON) the table renderer consumes.
    const sheets: Record<string, unknown> = {};
    for (const name of wb.SheetNames) {
      sheets[name] = XLSX.utils.sheet_to_json(wb.Sheets[name], { header: 1, defval: null });
    }
    return { sheets };
  },

  /** OCR status + extracted text for one document (the "accessibility
   *  consumer" of the capture pipeline — read-only). Poll this after an
   *  upload to surface Processing / Completed / Failed + the extracted text. */
  ocrExtraction: (clientFileId: string, documentId: string) =>
    authClient
      .get<OcrExtractionResponse>(`${CF}/${clientFileId}/documents/${documentId}/extraction`)
      .then((r) => r.data),

  /** This document's activity feed (audit events, newest first). */
  documentActivity: (clientFileId: string, documentId: string) =>
    authClient.get<DocumentActivityItem[]>(`${CF}/${clientFileId}/documents/${documentId}/activity`).then((r) => r.data),

  // ── General Inbox (Mode A: unfiled documents, clientFileId null) ──────────
  /** The firm's unfiled inbox documents, newest first. `clientFileId` is null
   *  on each row until the pipeline files it; filing removes it from the tray. */
  inboxDocuments: (includeDeleted = false) =>
    authClient
      .get<InboxDocumentResponse[]>(`/api/v1/inbox/documents${includeDeleted ? '?includeDeleted=true' : ''}`)
      .then((r) => r.data),

  /** OCR status + extracted text for one inbox document (no client file in the
   *  path). Poll after an inbox upload to surface Processing / Completed /
   *  Failed + the extracted text; authorization is the active tenant/firm
   *  context, not a client-file grant. */
  inboxOcrExtraction: (documentId: string) =>
    authClient
      .get<OcrExtractionResponse>(`/api/v1/inbox/documents/${documentId}/extraction`)
      .then((r) => r.data),

  documents: (
    clientFileId: string,
    folderId?: string,
    includeDeleted?: boolean,
    opts?: { sortBy?: 'name' | 'date'; sortDir?: 'asc' | 'desc'; starredOnly?: boolean },
  ) => {
    const p = new URLSearchParams();
    if (folderId) p.set('folderId', folderId);
    if (includeDeleted) p.set('includeDeleted', 'true');
    if (opts?.sortBy) p.set('sortBy', opts.sortBy);
    if (opts?.sortDir) p.set('sortDir', opts.sortDir);
    if (opts?.starredOnly) p.set('starredOnly', 'true');
    const s = p.toString();
    return authClient.get<DocumentResponse[]>(`${CF}/${clientFileId}/documents${s ? `?${s}` : ''}`).then((r) => r.data);
  },

  // ── Drive v2 (V28): status strip, favourites, bulk ops, storage, disposal ──

  /** Advance a document through the status strip (§7.2). */
  setDocumentStatus: (clientFileId: string, documentId: string, status: DocumentStatus) =>
    authClient.patch<DocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/status`, { status }).then((r) => r.data),

  /** Star / unstar a document (Favourites, §7.2). */
  toggleStar: (clientFileId: string, documentId: string) =>
    authClient.post<DocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/star`, {}).then((r) => r.data),

  /** Bulk move: move selected documents into a folder (or root). */
  bulkMove: (clientFileId: string, documentIds: string[], targetFolderId: string | null) =>
    authClient.post<{ moved: number }>(`${CF}/${clientFileId}/documents/bulk/move`, { documentIds, targetFolderId }).then((r) => r.data),

  /** Bulk copy: duplicate selected documents into a target folder.
   *  Returns how many were copied + which were skipped (a document whose
   *  source file is missing from storage, or that lives in another client
   *  file, is skipped — it never aborts the whole batch). */
  bulkCopy: (clientFileId: string, documentIds: string[], targetFolderId: string | null) =>
    authClient.post<BulkResult>(`${CF}/${clientFileId}/documents/bulk/copy`, { documentIds, targetFolderId }).then((r) => r.data),

  /** Bulk soft-delete: send selected documents to the recycle bin (retention-protected ones are skipped). */
  bulkDelete: (clientFileId: string, documentIds: string[]) =>
    authClient.post<BulkResult>(`${CF}/${clientFileId}/documents/bulk/delete`, { documentIds }).then((r) => r.data),

  /** Storage usage + firm quota (dashboard panel, §5). */
  storageUsage: (clientFileId: string) =>
    authClient.get<StorageUsage>(`${CF}/${clientFileId}/storage-usage`).then((r) => r.data),

  /** Issue a deletion/disposal certificate for a recycle-bin item (§8). */
  deletionCertificate: (clientFileId: string, documentId: string) =>
    authClient.post<DeletionCertificate>(`${CF}/${clientFileId}/documents/${documentId}/deletion-certificate`, {}).then((r) => r.data),

  /** Disposal-eligible date automation (§8): when the item may be disposed. */
  disposalEligibleDate: (clientFileId: string, documentId: string) =>
    authClient.get<{ eligibleDate: string | null }>(`${CF}/${clientFileId}/documents/${documentId}/disposal-eligible-date`).then((r) => r.data),

  // ── Drive v2 (V28): firm-level storage + settings (dashboard / Settings UI) ──

  /** Firm-wide storage usage + quota across all client files (§5). */
  firmStorageUsage: () =>
    authClient.get<StorageUsage>(`/api/v1/firms/storage-usage`).then((r) => r.data),

  /** The caller firm's drive + sharing settings. */
  firmSettings: () =>
    authClient.get<FirmSettings>(`/api/v1/firms/settings`).then((r) => r.data),

  /** Update the caller firm's drive + sharing settings (firm:write). */
  updateFirmSettings: (patch: Partial<FirmSettings>) =>
    authClient.put<FirmSettings>(`/api/v1/firms/settings`, patch).then((r) => r.data),

  upload: (clientFileId: string, file: File, onProgress?: (fraction: number) => void, folderId?: string | null) =>
    new Promise<DocumentUploadResponse>((resolve, reject) => {
      const form = new FormData();
      form.append('file', file);
      if (folderId) form.append('folderId', folderId);
      // Do NOT set Content-Type manually: the browser must compute
      // "multipart/form-data; boundary=…" itself — a hand-set header drops
      // the boundary and the server cannot parse the parts.
      authClient
        .post(`${CF}/${clientFileId}/upload`, form, {
          onUploadProgress: (e) => {
            if (onProgress && e.total) onProgress(e.loaded / e.total);
          },
        })
        .then((r) => resolve(r.data))
        .catch(reject);
    }),

  /**
   * Phase 1 / PRD §6.7 Mode A: upload one document into the firm's GENERAL
   * INBOX TRAY — no client file is selected or sent. Tenant + firm derive
   * from the Bearer token server-side; the response's `clientFileId` is
   * null and the capture pipeline runs client matching later.
   */
  uploadInbox: (file: File, onProgress?: (fraction: number) => void) =>
    new Promise<DocumentUploadResponse>((resolve, reject) => {
      const form = new FormData();
      form.append('file', file);
      authClient
        .post('/api/v1/inbox/upload', form, {
          onUploadProgress: (e) => {
            if (onProgress && e.total) onProgress(e.loaded / e.total);
          },
        })
        .then((r) => resolve(r.data))
        .catch(reject);
    }),

  download: (clientFileId: string, documentId: string, filename: string) =>
    new Promise<void>((resolve, reject) => {
      authClient
        .get(`${CF}/${clientFileId}/documents/${documentId}/download`, { responseType: 'blob' })
        .then((r) => {
          const url = URL.createObjectURL(r.data as Blob);
          const a = document.createElement('a');
          a.href = url;
          a.download = filename;
          document.body.appendChild(a);
          a.click();
          a.remove();
          window.setTimeout(() => URL.revokeObjectURL(url), 30000);
          resolve();
        })
        .catch(reject);
    }),

  versions: (clientFileId: string, documentId: string) =>
    authClient.get<DocumentVersionResponse[]>(`${CF}/${clientFileId}/documents/${documentId}/versions`).then((r) => r.data),

  restoreVersion: (clientFileId: string, documentId: string, version: number) =>
    authClient
      .post<DocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/versions/${version}/restore`, {})
      .then((r) => r.data),

  renameDocument: (clientFileId: string, documentId: string, newName: string) =>
    authClient.put<DocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/rename`, { newName }).then((r) => r.data),

  moveDocument: (clientFileId: string, documentId: string, folderId: string | null) =>
    authClient.put<DocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/move`, { folderId }).then((r) => r.data),

  /** Duplicate (copy) a document. [folderId] is the destination folder inside
   *  the document's own client file (null/undefined = beside its original).
   *  The original is left untouched; the copy is version 1. */
  duplicateDocument: (clientFileId: string, documentId: string, folderId?: string | null) =>
    authClient
      .post<DuplicateDocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/duplicate`, { folderId: folderId ?? null })
      .then((r) => r.data),

  // ── Recycle bin + retention ────────────────────────────────────────────────
  deleteDocument: (clientFileId: string, documentId: string) =>
    authClient.delete(`${CF}/${clientFileId}/documents/${documentId}`).then((r) => r.data),

  restoreDocument: (clientFileId: string, documentId: string) =>
    authClient.post<DocumentResponse>(`${CF}/${clientFileId}/documents/${documentId}/restore`, {}).then((r) => r.data),

  recycleBin: (clientFileId: string) =>
    authClient.get<DocumentResponse[]>(`${CF}/${clientFileId}/recycle-bin`).then((r) => r.data),

  purgeDocument: (clientFileId: string, documentId: string) =>
    authClient.delete(`${CF}/${clientFileId}/documents/${documentId}/purge`).then((r) => r.data),

  /** Apply delete-protection to a document. `retentionUntil` is the absolute
   *  instant the expiry is computed from; `retentionTimezone` (IANA zone the
   *  expiry was entered in) is stored alongside it so the UI can re-display
   *  the expiry in the same zone. Existing periods/behaviour unchanged. */
  setRetention: (
    clientFileId: string,
    documentId: string,
    retentionClass: string,
    retentionUntil: string,
    retentionTimezone?: string,
  ) =>
    authClient
      .post(`${CF}/${clientFileId}/documents/${documentId}/retention`, {
        retentionClass,
        retentionUntil,
        retentionTimezone,
      })
      .then((r) => r.data),

  // ── Firm-level recycle bin (aggregate across the caller's client files) ──

  firmRecycleBin: (params?: {
    page?: number;
    size?: number;
    sortBy?: 'deletedDate' | 'name' | 'clientName' | 'deletedBy';
    sortDirection?: 'ASC' | 'DESC';
  }) => {
    const q = new URLSearchParams();
    if (params?.page != null) q.set('page', String(params.page));
    if (params?.size != null) q.set('size', String(params.size));
    if (params?.sortBy) q.set('sortBy', params.sortBy);
    if (params?.sortDirection) q.set('sortDirection', params.sortDirection);
    const s = q.toString();
    return authClient.get<RecycleBinPage>('/api/v1/recycle-bin' + (s ? `?${s}` : '')).then((r) => r.data);
  },

  /** "Purge all" (head "Delete all"): permanently delete every restorable,
   *  writable soft-deleted document the caller can reach. Retention-protected
   *  / non-writable items are skipped, never deleted. [documentIds] scopes
   *  the batch to a row selection; omitted/empty = the whole bin. */
  purgeAllRecycleBin: (documentIds?: string[]) =>
    authClient
      .post<PurgeAllResponse>('/api/v1/recycle-bin/purge-all', { documentIds: documentIds ?? [] })
      .then((r) => r.data),

  /** "Restore all" (head "Restore all"): restore every restorable, writable
   *  soft-deleted document back to its original folder. Retention-protected /
   *  non-writable items are skipped, never forced. [documentIds] scopes the
   *  batch to a row selection; omitted/empty = the whole bin. */
  restoreAllRecycleBin: (documentIds?: string[]) =>
    authClient
      .post<RestoreAllResponse>('/api/v1/recycle-bin/restore-all', { documentIds: documentIds ?? [] })
      .then((r) => r.data),

  /** Firm-wide media listing for the Videos / Photos / Audio sections —
   *  media across every client file the caller can read, filtered to one
   *  MIME family. Reads the persisted `files` rows, so uploads re-appear
   *  after a refresh. Reuses the same document records Smart Drive lists
   *  (no duplicate rows); playback/download/preview stay on the
   *  per-document routes keyed by documentId/clientFileId. */
  mediaDocuments: (type: 'video' | 'image' | 'audio') =>
    authClient.get<MediaDocument[]>(`/api/v1/media/${type}`).then((r) => r.data),

  clearRetention: (clientFileId: string, documentId: string) =>
    authClient.delete(`${CF}/${clientFileId}/documents/${documentId}/retention`).then((r) => r.data),

  // ── Folders (§7.2) ──────────────────────────────────────────────────────────
  folders: (clientFileId: string) =>
    authClient.get<FolderResponse[]>(`${CF}/${clientFileId}/folders`).then((r) => r.data),

  folderCategories: (clientFileId: string) =>
    authClient.get<DocumentCategoryResponse[]>(`${CF}/${clientFileId}/folder-categories`).then((r) => r.data),

  createFinancialYear: (clientFileId: string, startYear: number) =>
    authClient.post<FolderResponse[]>(`${CF}/${clientFileId}/financial-years`, { startYear }).then((r) => r.data),

  deleteFolder: (clientFileId: string, folderId: string) =>
    authClient.delete(`${CF}/${clientFileId}/folders/${folderId}`),

  createFolder: (clientFileId: string, name: string, parentId?: string) =>
    authClient.post<FolderResponse>(`${CF}/${clientFileId}/folders`, { name, parentId: parentId ?? null }).then((r) => r.data),

  renameFolder: (clientFileId: string, folderId: string, patch: { name?: string; parentId?: string | null; sortOrder?: number }) =>
    authClient.put<FolderResponse>(`${CF}/${clientFileId}/folders/${folderId}`, patch).then((r) => r.data),

  /** Re-parent a folder. `toParentId: null` moves it BACK TO THE ROOT —
   *  the explicit `parentChanged` flag is what makes null mean "root"
   *  rather than "no change" on the server. */
  moveFolder: (clientFileId: string, folderId: string, toParentId: string | null) =>
    authClient
      .put<FolderResponse>(`${CF}/${clientFileId}/folders/${folderId}`, {
        parentChanged: true,
        parentId: toParentId,
      })
      .then((r) => r.data),

  // ── Share links (§10) ──────────────────────────────────────────────────────
  shareLinks: (clientFileId: string) =>
    authClient.get<ShareLinkResponse[]>(`${CF}/${clientFileId}/share-links`).then((r) => r.data),

  /**
   * Create a share link. Drive v2 (V28): [scope] defaults to 'DOCUMENT'
   * (the client file's latest document, or [documentId] when set). 'FOLDER'
   * shares every live document in [folderId] — the public page lists them.
   * [watermark] is a per-link override (null = inherit the firm setting).
   */
  createShareLink: (
    clientFileId: string,
    body: {
      access?: 'VIEW' | 'DOWNLOAD';
      expiresAt?: string | null;
      password?: string;
      maxDownloads?: number | null;
      scope?: 'DOCUMENT' | 'FOLDER';
      documentId?: string | null;
      folderId?: string | null;
      watermark?: boolean | null;
    } = {},
  ) =>
    authClient.post<ShareLinkResponse>(`${CF}/${clientFileId}/share-links`, body).then((r) => r.data),

  revokeShareLink: (clientFileId: string, shareLinkId: string) =>
    authClient.delete<ShareLinkResponse>(`${CF}/${clientFileId}/share-links/${shareLinkId}`).then((r) => r.data),

  shareLinkAccessLogs: (clientFileId: string, shareLinkId: string) =>
    authClient.get<ShareLinkAccessLog[]>(`${CF}/${clientFileId}/share-links/${shareLinkId}/access-logs`).then((r) => r.data),

  // ── Public share-link view (no JWT — external visitors) ───────────────────
  /** What a shared link points at (name, size, version, watermark flag).
   *  Drive v2 (V28): FOLDER-scope links return the folder's document listing
   *  in [documents] (each entry is itself a valid download). */
  publicShareInfo: async (token: string, password?: string | null) => {
    // Fargate idle-sleep wake window: retry transient 5xx so the first hit
    // on a waking task doesn't surface a 502 to the external visitor.
    for (let i = 0; i < 4; i++) {
      try {
        const r = await axios.get('/api/share/' + encodeURIComponent(token), { params: { password } });
        return r.data as PublicShareInfo;
      } catch (e) {
        const status = (e as { response?: { status?: number } }).response?.status;
        if (status && status >= 500 && status < 600 && i < 3) {
          await new Promise((res) => setTimeout(res, 800 * 2 ** i));
          continue;
        }
        throw e; // 4xx (bad password / unknown token) is final — no retry.
      }
    }
    throw new Error('share fetch failed');
  },

  /** Download the shared document's bytes (triggers a browser save).
   *  For a FOLDER-scope link, [documentId] selects one listed document;
   *  absent = the first one (DOCUMENT-scope links ignore it). */
  publicShareDownload: (token: string, password?: string | null, documentId?: string | null) =>
    axios
      .get('/api/share/' + encodeURIComponent(token), {
        params: { download: 1, password, documentId },
        responseType: 'blob',
      })
      .then((r) => {
        const cd = (r.headers['content-disposition'] as string | undefined) ?? '';
        const m = cd.match(/filename\*?=(?:UTF-8'')?("?)([^";]+)\1/i);
        const name = m ? m[2] : 'document';
        const url = URL.createObjectURL(r.data as Blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = name;
        document.body.appendChild(a);
        a.click();
        a.remove();
        URL.revokeObjectURL(url);
      }),
};

/** Public share-link payload. Drive v2 (V28): DOCUMENT links keep the legacy
 *  single-document shape; FOLDER links carry [folderName] + [documents]. */
export interface PublicShareInfo {
  documentId: string;
  originalName: string;
  mimeType: string | null;
  sizeBytes: number;
  sha256: string | null;
  version: number;
  watermarkEnabled: boolean;
  clientFileId: string;
  /** 'DOCUMENT' (legacy) or 'FOLDER'. Absent/undefined = DOCUMENT. */
  scope?: string | null;
  /** The shared folder (FOLDER scope only). */
  folderId?: string | null;
  /** Folder display name (FOLDER scope only). */
  folderName?: string | null;
  /** The folder's live documents (FOLDER scope only). */
  documents?: PublicShareInfo[] | null;
  /** Recipient permission: 'VIEW' (preview only, no download) or 'DOWNLOAD'. */
  accessKind?: string | null;
}

export type { ClientFile };
