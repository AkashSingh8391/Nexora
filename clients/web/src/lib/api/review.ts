import { authClient } from './authClient';

/**
 * Phase 5 — Staff review-queue API surface (capture-service `/api/v1/staff`).
 *
 * The review queue, its per-document detail (OCR text / metadata /
 * classification + alternatives / history), the original-document preview
 * bytes, and the review actions (claim / decide / approve) all live on
 * capture-service's staff REST facade, NOT core-app. Every call rides the
 * shared `authClient` (Bearer token + 401 auto-refresh); the Vite proxy
 * routes `/api/v1/staff` to capture-service (:8085) in dev.
 *
 * The backend resolves the acting tenant/firm from the verified JWT — the
 * frontend NEVER sends or guesses a tenant/firm id. Client ids come back in
 * the rows; their NAMES are resolved server-side (`/review-queue/clients`)
 * so the UI only ever displays a name the backend authorised.
 */

const B = '/api/v1/staff/review-queue';

// ── Enums (mirror capture-service) ───────────────────────────────────────────

export type ReviewStatus = 'PENDING' | 'IN_REVIEW' | 'APPROVED' | 'CORRECTED' | 'REJECTED';

export const REVIEW_STATUSES: readonly ReviewStatus[] = ['PENDING', 'IN_REVIEW', 'APPROVED', 'CORRECTED', 'REJECTED'];

/** The 9 PRD classification categories (the "Category" filter / correction). */
export const REVIEW_CATEGORIES = [
  'IDENTITY_AML',
  'ENGAGEMENT_LETTERS',
  'SOURCE_FINANCIAL_RECORDS',
  'COMPLIANCE_OUTPUTS',
  'FILING_EVIDENCE',
  'CLIENT_APPROVALS_SIGNATURES',
  'WORKING_PAPERS',
  'ADVICE_CORRESPONDENCE',
  'INTERNAL_FIRM_RECORDS',
] as const;

/** The known document types (correction pickers — the backend rejects
 *  invented values with a 400, so only these are offered). */
export const REVIEW_DOC_TYPES = [
  'PASSPORT',
  'DRIVING_LICENCE',
  'IDENTITY_CARD',
  'SELF_CERTIFICATION',
  'ENGAGEMENT_LETTER',
  'BANK_STATEMENT',
  'INVOICE',
  'PAYROLL',
  'VAT_RETURN',
  'TAX_COMPUTATION',
  'FILING_CONFIRMATION',
  'SIGNED_APPROVAL',
  'RECONCILIATION',
  'TRIAL_BALANCE',
  'ADVISORY_LETTER',
  'EMAIL_CORRESPONDENCE',
  'FIRM_POLICY',
] as const;

/** The confidence-engine gate tags that a "Review reason" can carry — the
 *  free-text `reason` filter does a substring match, so each tag narrows. */
export const REVIEW_REASON_TAGS = [
  'MULTIPLE_CLIENT_MATCHES',
  'NO_CLIENT_MATCH',
  'LOW_CLASSIFICATION_CONFIDENCE',
  'WEAK_CLIENT_MATCH',
  'LOW_MATCHING_CONFIDENCE',
  'POOR_OCR_QUALITY',
  'METADATA_MISSING',
  'METADATA_INCOMPLETE',
  'CONFLICTING_EXTRACTED_DATA',
  'NOT_CLASSIFIED',
] as const;

/**
 * The canonical category for each document type — mirrors capture-service's
 * `DocumentType` enum (`type.category`). This is the single source of truth
 * for "which types belong to which category" and drives the
 * category-dependent type picker in the correction form (PRD §8.2). It is
 * derived from the backend taxonomy, NOT an invented list: `IDENTITY_CARD`
 * lives under IDENTITY_AML and `TRIAL_BALANCE` under WORKING_PAPERS exactly
 * as the enum defines them, even where a looser "initial" mapping would
 * differ.
 */
export const REVIEW_TYPE_CATEGORY: Record<string, string> = {
  PASSPORT: 'IDENTITY_AML',
  DRIVING_LICENCE: 'IDENTITY_AML',
  IDENTITY_CARD: 'IDENTITY_AML',
  SELF_CERTIFICATION: 'IDENTITY_AML',
  ENGAGEMENT_LETTER: 'ENGAGEMENT_LETTERS',
  BANK_STATEMENT: 'SOURCE_FINANCIAL_RECORDS',
  INVOICE: 'SOURCE_FINANCIAL_RECORDS',
  PAYROLL: 'SOURCE_FINANCIAL_RECORDS',
  VAT_RETURN: 'COMPLIANCE_OUTPUTS',
  TAX_COMPUTATION: 'COMPLIANCE_OUTPUTS',
  FILING_CONFIRMATION: 'FILING_EVIDENCE',
  SIGNED_APPROVAL: 'CLIENT_APPROVALS_SIGNATURES',
  RECONCILIATION: 'WORKING_PAPERS',
  TRIAL_BALANCE: 'WORKING_PAPERS',
  ADVISORY_LETTER: 'ADVICE_CORRESPONDENCE',
  EMAIL_CORRESPONDENCE: 'ADVICE_CORRESPONDENCE',
  FIRM_POLICY: 'INTERNAL_FIRM_RECORDS',
};

/** The types relevant to a category (the correction form's dependent picker).
 *  `null`/empty = no category chosen → offer the full set. Every one of the
 *  9 categories has at least one type in the taxonomy, so a known category
 *  never returns an empty list. */
export function reviewTypesForCategory(category: string | null | undefined): string[] {
  if (!category) return [...REVIEW_DOC_TYPES];
  const scoped = REVIEW_DOC_TYPES.filter((t) => REVIEW_TYPE_CATEGORY[t] === category);
  return scoped.length ? [...scoped] : [...REVIEW_DOC_TYPES];
}

function categoryLabel(c: string | null | undefined): string {
  if (!c) return '—';
  return c.replace(/_/g, ' ');
}
function docTypeLabel(t: string | null | undefined): string {
  if (!t) return '—';
  return t.replace(/_/g, ' ');
}
function statusLabel(s: string | null | undefined): string {
  if (!s) return '—';
  const map: Record<string, string> = {
    PENDING: 'Pending',
    IN_REVIEW: 'In review',
    APPROVED: 'Approved',
    CORRECTED: 'Corrected',
    REJECTED: 'Rejected',
  };
  return map[s] ?? s;
}
export { categoryLabel, docTypeLabel, statusLabel };

// ── Types (mirror the capture-service response shapes) ───────────────────────

export interface ReviewQueueItem {
  id: string;
  documentId: string;
  originalFilename: string | null;
  documentType: string | null;
  category: string | null;
  /** Raw metadata JSON string (the queue snapshot). */
  metadata: string | null;
  /** 0.0–1.0, or null when the pipeline did not score it. */
  classificationConfidence: number | null;
  clientMatchingConfidence: number | null;
  suggestedClientId: string | null;
  /** Resolved server-side when present in the paged listing. */
  suggestedClientName: string | null;
  reviewReason: string | null;
  status: ReviewStatus;
  assignedClientId: string | null;
  assignedClientName: string | null;
  assignedDocumentType: string | null;
  assignedCategory: string | null;
  reviewerUserId: string | null;
  reviewNotes: string | null;
  enqueuedAt: string | null;
  reviewedAt: string | null;
  updatedAt: string | null;
}

export interface ReviewQueuePageResponse {
  items: ReviewQueueItem[];
  /** This firm's live client id → display name (the name label source). */
  clientNames: Record<string, string>;
  total: number;
  page: number;
  size: number;
}

export interface ReviewListQuery {
  statuses?: ReviewStatus[];
  search?: string;
  docType?: string;
  category?: string;
  /** A client id (from the /clients map), matched suggested OR assigned. */
  client?: string;
  /** Substring match against the stored review-reason gate tags. */
  reason?: string;
  /** 0.0–1.0; hits either confidence scale. */
  minConfidence?: number;
  /** ISO-8601 instants (the "from" / "to" of the enqueued date range). */
  from?: string;
  to?: string;
  page?: number;
  size?: number;
}

export interface ReviewDetailResponse {
  item: ReviewQueueItem;
  confidenceRecord: {
    documentId: string;
    classificationConfidence: number;
    clientMatchingConfidence: number;
    overallDecision: string;
    reasons: string[];
    reviewStatus: string;
    suggestedClientId: string | null;
    assignedClientId: string | null;
  } | null;
}

export interface ReviewDocumentInfo {
  documentId: string;
  originalName: string | null;
  mimeType: string | null;
  sizeBytes: number | null;
  uploadedAt: string | null;
  clientFileId: string | null;
  inGeneralInbox: boolean;
  suggestedClientId: string | null;
  suggestedClientName: string | null;
  assignedClientId: string | null;
  assignedClientName: string | null;
}

export interface ReviewOcrText {
  documentId: string;
  /** PENDING when no extraction row yet; else the pipeline status. */
  status: string;
  fileType: string | null;
  totalPages: number | null;
  failedPages: number | null;
  fallbackPages: number | null;
  avgConfidence: number | null;
  combinedText: string | null;
  /** Raw JSON string of the per-page breakdown. */
  pagesJson: string | null;
  /** Raw JSON string of the {method: count} breakdown. */
  methodCounts: string | null;
  lastError: string | null;
}

export interface ReviewMetadata {
  documentId: string;
  status: string;
  errors: string | null;
  metadata: Record<string, unknown> | null;
  provenance: Record<string, unknown> | null;
  extractedAt: string | null;
}

export interface ClientCandidate {
  id: string;
  name: string;
  clientType: string | null;
  postcode: string | null;
  emails: string[];
  registrationNumber: string | null;
  clientReference: string | null;
}

export interface ReviewClassification {
  documentId: string;
  documentType: string | null;
  category: string | null;
  classificationStatus: string | null;
  classificationConfidence: number | null;
  matchingStatus: string | null;
  matchedClientId: string | null;
  matchingConfidence: number | null;
  documentExcerpt: string | null;
  errors: string | null;
  processedAt: string | null;
  classification: {
    documentType: string | null;
    category: string | null;
    status: string;
    confidence: number;
    reasons: string[];
  } | null;
  /** Every viable client alternative (the AMBIGUOUS case is the pick list). */
  clientMatching: {
    status: string;
    candidate: ClientCandidate | null;
    candidates: ClientCandidate[];
    matchedFields: string[];
    confidence: number;
    reasons: string[];
  } | null;
  clientName: string | null;
  version: number | null;
}

export interface ReviewHistoryEvent {
  action: string;
  resourceId: string | null;
  actorUserId: string | null;
  /** Raw JSON string of the sealed details. */
  details: string | null;
  occurredAt: string | null;
  chainSeq: number;
  eventHash: string | null;
}

export interface ReviewHistoryResponse {
  documentId: string;
  events: ReviewHistoryEvent[];
}

export interface DecidePayload {
  decision: ReviewStatus;
  assignedClientId?: string | null;
  assignedDocumentType?: string | null;
  assignedCategory?: string | null;
  notes?: string | null;
}

// ── H4 bulk assignment ────────────────────────────────────────────────────

/** One item in a bulk-assign request. `decision` defaults to CORRECTED on
 *  the backend (assigning a client/category IS a correction). */
export interface BulkAssignItem {
  documentId: string;
  decision?: ReviewStatus | null;
  assignedClientId?: string | null;
  assignedDocumentType?: string | null;
  assignedCategory?: string | null;
}

/** One item's outcome — the response is a partial-failure report: valid
 *  items apply, failed ones carry their reason, the others are untouched. */
export interface BulkAssignResult {
  documentId: string;
  success: boolean;
  status: string;
  error: string | null;
}

export interface BulkAssignResponse {
  total: number;
  succeeded: number;
  failed: number;
  results: BulkAssignResult[];
}

// ── Phase 6 — staff metadata corrections (the versioned, original-preserving model) ──

/** A single-field metadata correction (the backend rejects blank values,
 *  erases, and any field outside the known vocabulary — §2 "validate values,
 *  do not invent missing data"). */
export interface CorrectionPayload {
  field: string;
  value: string;
  reason?: string | null;
}

/** A versioned correction row (§7 audit: previous + new value, field, staff,
 *  timestamp). The ORIGINAL value is preserved on the row — never overwritten. */
export interface CorrectionRecord {
  documentId: string;
  field: string;
  originalValue: string | null;
  correctedValue: string;
  correctedBy: string;
  reason: string | null;
  version: number;
  correctedAt: string | null;
}

export type FilingMethod = 'AUTO' | 'STAFF_ASSISTED';

/** The document's filing destination + status (§8 / Phase 7 surface). */
export interface FilingLocation {
  documentId: string;
  status: string; // NOT_STARTED | PENDING | FILIED | FAILED | EXCEPTION (filing state, NOT doc lifecycle)
  finalFolderId: string | null;
  finalFolderPath: string | null;
  financialYear: string | null;
  method: string | null;
  originalStorageKey: string | null;
  filedAt: string | null;
  lastError: string | null;
}

/** The 12 staff-editable metadata groups (Phase 6 §2) mapped to the backend's
 *  correctable `document_metadata` keys (`CorrectionService.KNOWN_METADATA_FIELDS`).
 *  The UI offers only these — anything else is rejected by the backend 400. */
export const CORRECTABLE_METADATA_FIELDS: { key: string; label: string }[] = [
  { key: 'clientName', label: 'Client / business name' },
  { key: 'companyRegistrationNumber', label: 'Company registration no.' },
  { key: 'clientReferenceNumber', label: 'Client reference' },
  { key: 'documentTitle', label: 'Document title' },
  { key: 'documentDate', label: 'Document date' },
  { key: 'taxReference', label: 'Reference number' },
  { key: 'financialYear', label: 'Financial year' },
  { key: 'taxPeriod', label: 'Tax period' },
  { key: 'totalAmount', label: 'Amount' },
  { key: 'currency', label: 'Currency' },
  { key: 'businessAddress', label: 'Address' },
  { key: 'postcodes', label: 'Postcode' },
];

// ── Query-string builder (the `status` set is repeated, like Spring's Set) ──

export function reviewListQuery(q: ReviewListQuery): string {
  const p = new URLSearchParams();
  (q.statuses ?? []).forEach((s) => p.append('status', s));
  if (q.search) p.set('search', q.search);
  if (q.docType) p.set('docType', q.docType);
  if (q.category) p.set('category', q.category);
  if (q.client) p.set('client', q.client);
  if (q.reason) p.set('reason', q.reason);
  if (q.minConfidence != null) p.set('minConfidence', String(q.minConfidence));
  if (q.from) p.set('from', q.from);
  if (q.to) p.set('to', q.to);
  if (q.page != null) p.set('page', String(q.page));
  if (q.size != null) p.set('size', String(q.size));
  const s = p.toString();
  return s ? `?${s}` : '';
}

async function get<T>(url: string): Promise<T> {
  const r = await authClient.get<T>(url);
  return r.data;
}
async function post<T>(url: string, body?: unknown): Promise<T> {
  const r = await authClient.post<T>(url, body ?? {});
  return r.data;
}

// ── API ────────────────────────────────────────────────────────────────────────

export const reviewApi = {
  /** The paged, filterable worklist (the open PENDING + IN_REVIEW set by
   *  default; pass `statuses` to filter). `total` counts the FILTERED set. */
  list: (q: ReviewListQuery = {}) => get<ReviewQueuePageResponse>(`${B}${reviewListQuery(q)}`),

  /** This firm's live client id → display name map (the "Client" filter + labels). */
  clients: () => get<Record<string, string>>(`${B}/clients`),

  /** Detail + the persisted §6 confidence snapshot (the two confidences stay
   *  separate — no blended score). */
  detail: (documentId: string) => get<ReviewDetailResponse>(`${B}/${documentId}`),

  /** Original-document info (name / mime / size / uploaded / inbox-or-file). */
  document: (documentId: string) => get<ReviewDocumentInfo>(`${B}/${documentId}/document`),

  /** The document's latest OCR extraction (combined text + per-page state). */
  ocrText: (documentId: string) => get<ReviewOcrText>(`${B}/${documentId}/ocr-text`),

  /** The document's extracted metadata + OCR provenance. */
  metadata: (documentId: string) => get<ReviewMetadata>(`${B}/${documentId}/metadata`),

  /** The classification + matching result, incl. every viable alternative. */
  classification: (documentId: string) => get<ReviewClassification>(`${B}/${documentId}/classification`),

  /** This document's sealed review/filing audit trail, newest first. */
  history: (documentId: string, limit = 100) =>
    get<ReviewHistoryResponse>(`${B}/${documentId}/history?limit=${limit}`),

  /** The document's ORIGINAL BYTES for the inline preview (413 when the
   *  object exceeds the storage cap; 404 when it's gone from the firm). */
  previewBlob: (documentId: string) =>
    authClient
      .get(`${B}/${documentId}/preview`, { responseType: 'blob' })
      .then((r) => r.data as Blob),

  // ── Actions (§6) — all write-capability gated, decisions are FINAL ─────

  /** PENDING → IN_REVIEW (a reviewer claims the item). */
  claim: (documentId: string) => post<ReviewQueueItem>(`${B}/${documentId}/claim`),

  /** Record a final decision (APPROVED / CORRECTED / REJECTED). A CORRECTED
   *  decision requires at least one correction field; the backend 400s
   *  otherwise and 409s on re-deciding a final item. */
  decide: (documentId: string, payload: DecidePayload) => post<ReviewQueueItem>(`${B}/${documentId}/decision`, payload),

  /** Idempotent approve (records APPROVED; safe to re-send). */
  approve: (documentId: string) => post<ReviewQueueItem>(`${B}/${documentId}/approve`),

  /** H4 bulk assignment: assign a client +/or category to several open
   *  queue items in one call. Per-document outcomes (success + the
   *  resulting status, or the failure reason) are returned so the UI can
   *  display partial failures; the backend validates permissions, firm
   *  scope and values per document — a failed item never rolls back the
   *  others. */
  bulkAssign: (payload: { items: BulkAssignItem[]; notes?: string | null }) =>
    post<BulkAssignResponse>(`${B}/bulk-assign`, payload),

  // ── Phase 6 — staff metadata corrections (versioned, original-preserving) ──
  //    All on the existing `/api/v1/staff/documents/…` surface (Week-4),
  //    write-capability gated on the backend (403 for a read-only reviewer).

  /** Correct ONE metadata field (a new version; an unchanged value is a
   *  no-op). Blank / invented / empty values are rejected by the backend. */
  correct: (documentId: string, payload: CorrectionPayload) =>
    post<CorrectionRecord>(`/api/v1/staff/documents/${documentId}/corrections`, payload),

  /** The document's correction history (all fields, newest first, original
   *  value preserved on each row — §7 audit). */
  corrections: (documentId: string) =>
    get<CorrectionRecord[]>(`/api/v1/staff/documents/${documentId}/corrections`),

  // ── Phase 7 — filing surface (status + destination; the placement itself
  //    is the auto-file switch / an authorized trigger, NOT a UI move) ─────

  /** The document's filing record: destination folder + status + provenance.
   *  NOT_STARTED is returned when approval has not created a filing record yet. */
  filingLocation: (documentId: string) =>
    get<FilingLocation>(`/api/v1/staff/documents/${documentId}/filing-location`),

  /** Trigger / retry a filing placement for an approved document (an
   *  authorized staff action; idempotent on a FILIED record, §7). The
   *  backend returns the `FilingOutcome` (record + final destination). */
  fileDocument: (documentId: string, method: FilingMethod = 'STAFF_ASSISTED') =>
    post<Record<string, unknown>>(`/api/v1/staff/documents/${documentId}/file`, { method }),
};

// ── Preview-kind helper (which viewer to open for the document bytes) ────────

export type ReviewPreviewKind = 'pdf' | 'image' | 'docx' | 'xlsx' | 'other';

/** Map a document's MIME type to the in-app viewer (the PDF / image /
 *  DOCX / XLSX switch in the review screen). "other" → download hint. */
export function previewKindOf(mime: string | null | undefined): ReviewPreviewKind {
  switch (mime) {
    case 'application/pdf':
      return 'pdf';
    case 'application/msword':
    case 'application/vnd.openxmlformats-officedocument.wordprocessingml.document':
      return 'docx';
    case 'application/vnd.ms-excel':
    case 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet':
      return 'xlsx';
    default:
      if (mime?.startsWith('image/')) return 'image';
      return 'other';
  }
}

/** Parse the backend's raw JSON-string fields defensively (they may be
 *  absent or malformed without breaking the panel). */
export function parseJson<T>(raw: string | null | undefined): T | null {
  if (!raw) return null;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return null;
  }
}

