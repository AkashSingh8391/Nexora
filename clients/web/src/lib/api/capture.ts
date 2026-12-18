import { get, post } from './http';

/**
 * Sprint 6 — capture-service staff facade (the document pipeline §5–§13):
 * the review queue, staff corrections, automatic/staff-assisted filing and
 * the F3 document search + capture-log feed.
 *
 * The dev proxy routes `/api/v1/staff` (nothing more specific matches these
 * paths) to capture-service (:8085, CAPTURE_WEB_PORT) — the review queue and
 * the document search/capture-log families all live on that one service.
 * The Bearer token comes from the same auth store as every other client;
 * the service's JwtContextFilter reads `tid`/`fid`/`sub` exactly like
 * core-app's — no tenant headers are ever sent or read.
 */
const BASE = '/api/v1/staff';

/** The review-workflow states (document_review_queue.status). */
export type ReviewStatus = 'PENDING' | 'IN_REVIEW' | 'APPROVED' | 'CORRECTED' | 'REJECTED';
export const REVIEW_STATUSES: ReviewStatus[] = ['PENDING', 'IN_REVIEW', 'APPROVED', 'CORRECTED', 'REJECTED'];

/** One row of the firm's review queue (GET /review-queue, /review-queue/pending). */
export interface ReviewQueueItem {
  id: string;
  documentId: string;
  originalFilename: string | null;
  documentType: string | null;
  category: string | null;
  /** Raw metadata JSON (the pipeline's extraction snapshot). */
  metadata: string;
  classificationConfidence: number | null;
  clientMatchingConfidence: number | null;
  suggestedClientId: string | null;
  reviewReason: string | null;
  status: ReviewStatus;
  assignedClientId: string | null;
  assignedDocumentType: string | null;
  assignedCategory: string | null;
  reviewerUserId: string | null;
  reviewNotes: string | null;
  enqueuedAt: string | null;
  reviewedAt: string | null;
  updatedAt: string | null;
}

/** The §6 confidence snapshot behind a queue item (the two confidences
 *  stay separate — no blended score). */
export interface ConfidenceRecord {
  documentId: string;
  classificationConfidence: number | null;
  clientMatchingConfidence: number | null;
  overallDecision: string | null;
  reasons: string[] | null;
  reviewStatus: string | null;
  suggestedClientId: string | null;
  assignedClientId: string | null;
}

/** GET /review-queue/{documentId} → the item + its confidence snapshot. */
export interface ReviewDetail {
  item: ReviewQueueItem;
  confidenceRecord: ConfidenceRecord | null;
}

/** A reviewer's final decision (POST /review-queue/{documentId}/decision). */
export interface DecisionPayload {
  decision: 'APPROVED' | 'CORRECTED' | 'REJECTED';
  assignedClientId?: string | null;
  assignedDocumentType?: string | null;
  assignedCategory?: string | null;
  notes?: string | null;
}

/** The filing placement record (GET /documents/{documentId}/filing-location). */
export interface FilingLocation {
  documentId: string;
  status: string;
  finalFolderId: string | null;
  finalFolderPath: string | null;
  financialYear: string | null;
  method: string | null;
  originalStorageKey: string | null;
  filedAt: string | null;
  lastError: string | null;
}

/** The outcome of an explicit filing trigger (POST /documents/{id}/file). */
export interface FilingOutcome {
  documentId: string;
  status: string;
  finalFolderId: string | null;
  finalFolderPath: string | null;
  financialYear: string | null;
  method: string;
  reason: string | null;
}

/** A staff metadata correction (V6 document_corrections, append-only). */
export interface Correction {
  documentId: string;
  field: string;
  originalValue: string | null;
  correctedValue: string;
  correctedBy: string;
  reason: string | null;
  version: number;
  correctedAt: string | null;
}

// ── Sprint 6 (F3): the document search + capture-log feed ─────────────────

/** One row of the staff document search (GET /documents/search). */
export interface DocumentSearchHit {
  documentId: string;
  clientFileId: string;
  clientId: string | null;
  clientName: string | null;
  originalName: string | null;
  documentType: string | null;
  category: string | null;
  /** The capture channel that produced the document (upload_source). */
  source: string | null;
  uploadedAt: string | null;
  sizeBytes: number | null;
}

export interface DocumentSearchQuery {
  q?: string;
  clientId?: string;
  type?: string;
  category?: string;
  source?: string;
  from?: string;
  to?: string;
  limit?: number;
}

/** The F3 "capture log highlights" entry (GET /documents/capture-log). */
export interface CaptureLogEntry {
  documentId: string;
  originalName: string;
  source: string;
  uploadedBy: string | null;
  capturedAt: string | null;
  status: string;
}

export const captureApi = {
  // ── review queue (§5) ──
  /** The firm's open worklist (PENDING + IN_REVIEW). */
  pending: () => get<ReviewQueueItem[]>(`${BASE}/review-queue/pending`),
  /** Queue items in specific review states. */
  queue: (statuses: ReviewStatus[], limit = 100) =>
    get<ReviewQueueItem[]>(`${BASE}/review-queue`, { status: statuses, limit }),
  detail: (documentId: string) => get<ReviewDetail>(`${BASE}/review-queue/${documentId}`),
  claim: (documentId: string) => post<ReviewQueueItem>(`${BASE}/review-queue/${documentId}/claim`),
  decide: (documentId: string, body: DecisionPayload) =>
    post<ReviewQueueItem>(`${BASE}/review-queue/${documentId}/decision`, body),
  /** The idempotent approval (a repeated trigger re-runs the filing hand-off only). */
  approve: (documentId: string) => post<ReviewQueueItem>(`${BASE}/review-queue/${documentId}/approve`),

  // ── staff correction (§2) + filing (§12/§13) ──
  correct: (documentId: string, body: { field: string; value: string; reason?: string | null }) =>
    post<Correction>(`${BASE}/documents/${documentId}/corrections`, body),
  corrections: (documentId: string) => get<Correction[]>(`${BASE}/documents/${documentId}/corrections`),
  /** Trigger (or retry) the filing of an approved document. */
  file: (documentId: string, method: 'STAFF_ASSISTED' | 'MANUAL_RETRY' = 'STAFF_ASSISTED') =>
    post<FilingOutcome>(`${BASE}/documents/${documentId}/file`, { method }),
  filingLocation: (documentId: string) => get<FilingLocation>(`${BASE}/documents/${documentId}/filing-location`),

  // ── F3: document search + capture-log feed ──
  search: (query: DocumentSearchQuery = {}) => get<DocumentSearchHit[]>(`${BASE}/documents/search`, query),
  captureLog: (limit = 20) => get<CaptureLogEntry[]>(`${BASE}/documents/capture-log`, { limit }),
};
