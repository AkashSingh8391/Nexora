import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { AxiosError, type InternalAxiosRequestConfig } from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ReviewQueueDetailPage, ReviewQueuePage } from './ReviewQueue';
import {
  REVIEW_CATEGORIES,
  REVIEW_DOC_TYPES,
  REVIEW_TYPE_CATEGORY,
  reviewTypesForCategory,
} from '../../lib/api/review';
import type {
  ReviewClassification,
  ReviewDocumentInfo,
  ReviewHistoryResponse,
  ReviewMetadata,
  ReviewOcrText,
  ReviewQueueItem,
  ReviewQueuePageResponse,
} from '../../lib/api/review';

/**
 * Phase 5 — the review queue is no longer a session mock: these tests render
 * the pages with `lib/api/review` mocked (the API layer is the seam, the same
 * way `StaffClientDetail.test.tsx` mocks `lib/api/clients`) and a real
 * QueryClient. The fixture shapes are the capture-service `/api/v1/staff`
 * response shapes, so the screens run on exactly what the facade returns.
 *
 * The toast module is faked (calls captured, messages rendered into the
 * DOM) so the post-decision "left the document" toasts are assertable.
 */

const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  clients: vi.fn(),
  detail: vi.fn(),
  document: vi.fn(),
  ocrText: vi.fn(),
  metadata: vi.fn(),
  classification: vi.fn(),
  history: vi.fn(),
  previewBlob: vi.fn(),
  claim: vi.fn(),
  decide: vi.fn(),
  approve: vi.fn(),
  // Phase 6 correction + filing surface (driven by the new detail panels):
  correct: vi.fn(),
  corrections: vi.fn(),
  filingLocation: vi.fn(),
  fileDocument: vi.fn(),
}));

vi.mock('../../lib/api/review', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/review')>();
  return { ...actual, reviewApi: mocks };
});

// Phase 6 §4 — the client-assignment panel searches the firm's live clients
// through the core-app client API; the detail page now mounts that query.
const clientsMocks = vi.hoisted(() => ({ list: vi.fn() }));
vi.mock('../../lib/api/clients', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/clients')>();
  return { ...actual, clientsApi: { ...actual.clientsApi, list: clientsMocks.list } };
});

vi.mock('../auth/store', () => ({
  useAuthStore: (
    selector: (state: {
      user?: { id?: string; tenantId?: string; firmId?: string };
      hasPermission: (perm: string) => boolean;
    }) => unknown,
  ) =>
    selector({
      user: { id: 'u-1', tenantId: 't-1', firmId: 'f-1' },
      // the STAFF role carries client_file:write + clients:write — the
      // decision actions are therefore visible in these tests.
      hasPermission: (perm: string) => perm === 'client_file:write' || perm === 'clients:write',
    }),
}));

// the preview viewers' heavy deps stay out of the DOM tests:
vi.mock('mammoth', () => ({
  default: { convertToHtml: vi.fn().mockResolvedValue({ value: '<h1>Doc</h1>' }) },
}));
vi.mock('xlsx', () => ({
  read: vi.fn(() => ({ SheetNames: ['Sheet1'], Sheets: { Sheet1: {} } })),
  utils: { sheet_to_json: vi.fn(() => [['colA', 'colB'], [1, 2]]) },
}));

const toastPush = vi.fn();
vi.mock('../../components/ui', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../components/ui')>();
  return {
    ...actual,
    useToast: () => ({
      push: (kind: string, title: string, detail?: string) => {
        toastPush(kind, title, detail);
        const el = document.createElement('div');
        el.setAttribute('data-testid', 'toast');
        el.setAttribute('data-kind', kind);
        el.textContent = title;
        document.body.appendChild(el);
      },
      remove: () => undefined,
    }),
  };
});

vi.mock('../onboarding/Onboarding', () => ({
  Art: ({ name }: { name: string }) => <img alt={name} />,
}));

// ── fixtures (the capture-service response shapes) ───────────────────────────

function item(over: Partial<ReviewQueueItem> = {}): ReviewQueueItem {
  return {
    id: 'q-1',
    documentId: 'doc-1',
    originalFilename: 'Bank reconciliation.xlsx',
    documentType: 'RECONCILIATION',
    category: 'WORKING_PAPERS',
    metadata: null,
    classificationConfidence: 0.82,
    clientMatchingConfidence: 0.64,
    suggestedClientId: 'c-1',
    suggestedClientName: 'Rivermill Trading',
    reviewReason: 'LOW_MATCHING_CONFIDENCE: 0.64 < auto floor 0.70',
    status: 'PENDING',
    assignedClientId: null,
    assignedClientName: null,
    assignedDocumentType: null,
    assignedCategory: null,
    reviewerUserId: null,
    reviewNotes: null,
    enqueuedAt: '2026-12-01T09:00:00Z',
    reviewedAt: null,
    updatedAt: '2026-12-01T09:00:00Z',
    ...over,
  };
}

const CLIENT_NAMES: Record<string, string> = { 'c-1': 'Rivermill Trading', 'c-2': 'Crestfield Ltd' };

function listPage(over: Partial<ReviewQueuePageResponse> = {}): ReviewQueuePageResponse {
  return { items: [item()], clientNames: CLIENT_NAMES, total: 1, page: 0, size: 20, ...over };
}

function detailResp(): { item: ReviewQueueItem; confidenceRecord: import('../../lib/api/review').ReviewDetailResponse['confidenceRecord'] } {
  return {
    item: item(),
    confidenceRecord: {
      documentId: 'doc-1',
      classificationConfidence: 0.82,
      clientMatchingConfidence: 0.64,
      overallDecision: 'REVIEW_REQUIRED',
      reasons: ['LOW_MATCHING_CONFIDENCE'],
      reviewStatus: 'PENDING',
      suggestedClientId: 'c-1',
      assignedClientId: null,
    },
  };
}

function classificationResp(): ReviewClassification {
  return {
    documentId: 'doc-1',
    documentType: 'RECONCILIATION',
    category: 'WORKING_PAPERS',
    classificationStatus: 'CLASSIFIED',
    classificationConfidence: 0.82,
    matchingStatus: 'AMBIGUOUS',
    matchedClientId: null,
    matchingConfidence: 0.64,
    documentExcerpt: null,
    errors: null,
    processedAt: '2026-12-01T09:00:00Z',
    classification: {
      documentType: 'RECONCILIATION',
      category: 'WORKING_PAPERS',
      status: 'CLASSIFIED',
      confidence: 0.82,
      reasons: ['signal: bank reconciliation'],
    },
    clientMatching: {
      status: 'AMBIGUOUS',
      candidate: null,
      candidates: [
        { id: 'c-1', name: 'Rivermill Trading', clientType: 'LIMITED_COMPANY', postcode: 'W1A 1AA', emails: [], registrationNumber: null, clientReference: null },
        { id: 'c-2', name: 'Crestfield Ltd', clientType: 'SOLE_TRADER', postcode: null, emails: [], registrationNumber: null, clientReference: null },
      ],
      matchedFields: ['name'],
      confidence: 0.64,
      reasons: ['two viable candidates'],
    },
    clientName: null,
    version: 1,
  };
}

function documentInfo(): ReviewDocumentInfo {
  return {
    documentId: 'doc-1',
    originalName: 'Bank reconciliation.xlsx',
    mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    sizeBytes: 24576,
    uploadedAt: '2026-12-01T09:00:00Z',
    clientFileId: null,
    inGeneralInbox: true,
    suggestedClientId: 'c-1',
    suggestedClientName: 'Rivermill Trading',
    assignedClientId: null,
    assignedClientName: null,
  };
}

function ocrText(): ReviewOcrText {
  return {
    documentId: 'doc-1',
    status: 'SUCCESS',
    fileType: 'xlsx',
    totalPages: null,
    failedPages: null,
    fallbackPages: 1,
    avgConfidence: 0.93,
    combinedText: 'Bank of Rivermill — 1 December\nClosing balance 12,345.67',
    pagesJson: null,
    methodCounts: JSON.stringify({ native: 1 }),
    lastError: null,
  };
}

function metadataResp(): ReviewMetadata {
  return {
    documentId: 'doc-1',
    status: 'EXTRACTED',
    errors: null,
    metadata: { clientName: 'Rivermill Trading', financialYear: '2025/26', totalAmount: '1250.00' },
    provenance: { provider: 'native-xlsx' },
    extractedAt: '2026-12-01T09:00:05Z',
  };
}

function historyResp(): ReviewHistoryResponse {
  return {
    documentId: 'doc-1',
    events: [
      { action: 'document_review.claimed', resourceId: 'doc-1', actorUserId: 'u-1', details: '{}', occurredAt: '2026-12-02T10:00:00Z', chainSeq: 2, eventHash: 'h2' },
      { action: 'document_review.enqueued', resourceId: 'doc-1', actorUserId: null, details: '{}', occurredAt: '2026-12-01T09:00:00Z', chainSeq: 1, eventHash: 'h1' },
    ],
  };
}

// ── Phase 6 fixtures (corrections + filing + firm-client search) ─────────────

/** `apiStatusOf` reads the HTTP code only off a real `AxiosError` — the filing
 *  panel relies on that to render a 404 as an empty state, not an error. */
function httpError(status: number, message: string): AxiosError {
  const config = {} as InternalAxiosRequestConfig;
  return new AxiosError(
    message,
    String(status),
    config,
    undefined,
    { data: {}, status, statusText: 'err', headers: {}, config } as never,
  );
}

function correctionsResp(): import('../../lib/api/review').CorrectionRecord[] {
  return [
    {
      documentId: 'doc-1',
      field: 'taxReference',
      originalValue: 'REF-000',
      correctedValue: 'REF-111',
      correctedBy: 'u-1',
      reason: 'typo in reference',
      version: 2,
      correctedAt: '2026-12-03T11:00:00Z',
    },
  ];
}

function filingLocationResp(): import('../../lib/api/review').FilingLocation {
  return {
    documentId: 'doc-1',
    status: 'FILIED',
    finalFolderId: 'fold-9',
    finalFolderPath: 'Rivermill Trading / FY 2026/27 / Working Papers',
    financialYear: '2026/27',
    method: 'STAFF_ASSISTED',
    originalStorageKey: 'wasabi://haawks/tenants/t-1/firms/f-1/inbox/doc-1.xlsx',
    filedAt: '2026-12-03T12:00:00Z',
    lastError: null,
  };
}

function firmClientsResp(): import('../../lib/api/clients').ClientListResponse {
  return {
    clients: [
      {
        id: 'c-1',
        name: 'Rivermill Trading',
        clientType: 'LIMITED_COMPANY',
        emails: ['ap@rivermill.co.uk'],
        phone: null,
        address: null,
        status: 'ACTIVE',
        clientFileId: 'cf-1',
        createdAt: '2025-01-01T00:00:00Z',
        updatedAt: '2025-01-01T00:00:00Z',
      },
      {
        id: 'c-2',
        name: 'Crestfield Ltd',
        clientType: 'SOLE_TRADER',
        emails: [],
        phone: null,
        address: null,
        status: 'ACTIVE',
        clientFileId: 'cf-2',
        createdAt: '2025-01-02T00:00:00Z',
        updatedAt: '2025-01-02T00:00:00Z',
      },
    ],
    pagination: { page: 0, size: 50, totalElements: 2, totalPages: 1, hasNext: false, hasPrevious: false },
  };
}

/** The xlsx preview path reads `blob.arrayBuffer()` — the jsdom Blob has no
 *  such method, so the fixture pretends to be one. */
function fakeSheetBlob(): unknown {
  return { arrayBuffer: async () => new ArrayBuffer(0) };
}

function setupMocks(opts: { withList?: boolean } = {}) {
  mocks.clients.mockResolvedValue(CLIENT_NAMES);
  if (opts.withList !== false) mocks.list.mockResolvedValue(listPage());
  mocks.detail.mockResolvedValue(detailResp());
  mocks.document.mockResolvedValue(documentInfo());
  mocks.ocrText.mockResolvedValue(ocrText());
  mocks.metadata.mockResolvedValue(metadataResp());
  mocks.classification.mockResolvedValue(classificationResp());
  mocks.history.mockResolvedValue(historyResp());
  mocks.previewBlob.mockResolvedValue(fakeSheetBlob());
  mocks.claim.mockResolvedValue(item({ status: 'IN_REVIEW' }));
  mocks.decide.mockResolvedValue(item({ status: 'CORRECTED' }));
  mocks.approve.mockResolvedValue(item({ status: 'APPROVED' }));
  // Phase 6 — the correction / filing / firm-client surface the detail panels mount:
  mocks.corrections.mockResolvedValue(correctionsResp());
  mocks.correct.mockResolvedValue(correctionsResp()[0]);
  mocks.filingLocation.mockResolvedValue(filingLocationResp());
  mocks.fileDocument.mockResolvedValue({ documentId: 'doc-1', status: 'FILIED' });
  clientsMocks.list.mockResolvedValue(firmClientsResp());
}

function renderRoute(path: string) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      { path: '/staff/review-queue', element: <ReviewQueuePage /> },
      { path: '/staff/review-queue/:docId', element: <ReviewQueueDetailPage /> },
    ],
    { initialEntries: [path] },
  );
  return render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  // the pdf/image preview path hands a blob to URL.createObjectURL — jsdom
  // has no implementation, so no fixture can ever throw on it:
  if (typeof URL.createObjectURL !== 'function') {
    URL.createObjectURL = () => 'blob:mock';
    URL.revokeObjectURL = () => undefined;
  }
});

afterEach(() => {
  cleanup();
  // the mocked useToast appends its nodes directly to document.body (outside
  // the React tree), so testing-library's cleanup() leaves them behind and
  // they leak into the next test — sweep them so each test sees only its own
  // toasts (matching the real ToastProvider's single-region surface).
  document.querySelectorAll('[data-testid="toast"]').forEach((el) => el.remove());
  vi.clearAllMocks();
});

// ════ LIST — the paged, filterable worklist ════

describe('ReviewQueuePage — the real worklist', () => {
  it('lists database-backed rows: server-resolved client names, both confidences, the raw reason and the status', async () => {
    setupMocks();
    renderRoute('/staff/review-queue');

    expect(await screen.findByText('Bank reconciliation.xlsx')).toBeInTheDocument();
    // the row's client label is the SERVER-resolved name (embedded row field):
    const rows = screen.getAllByText('Rivermill Trading');
    expect(rows.length).toBeGreaterThanOrEqual(1);
    // category + doc-type cells (the label helpers keep the enum's casing):
    expect(screen.getAllByText('WORKING PAPERS').length).toBeGreaterThanOrEqual(1);
    expect(screen.getByRole('option', { name: 'RECONCILIATION' })).toBeInTheDocument();
    // both confidence values, kept separate in one cell:
    expect(screen.getByText('82%')).toBeInTheDocument(); // classification
    expect(screen.getByText('64%')).toBeInTheDocument(); // matching
    // the raw gate-tag reason, as stored by the pipeline:
    expect(screen.getByText(/LOW_MATCHING_CONFIDENCE/)).toBeInTheDocument();
    // the status badge + the filtered-total count line:
    expect(screen.getAllByText('Pending').length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText('1 document awaiting review')).toBeInTheDocument();
  });

  it('sends the filters as the backend query params (client = the id, never a name)', async () => {
    setupMocks();
    mocks.list.mockResolvedValue(listPage({ total: 2, page: 1 }));
    renderRoute('/staff/review-queue');
    await screen.findByText('Bank reconciliation.xlsx');

    const user = await userEvent.setup();
    await user.selectOptions(screen.getByLabelText('Filter by client'), 'c-2');
    await user.selectOptions(screen.getByLabelText('Filter by minimum confidence'), '0.8');

    // the LAST list call (after both filters settled) carries them:
    const lastCall = mocks.list.mock.calls[mocks.list.mock.calls.length - 1]![0];
    expect(lastCall.client).toBe('c-2'); // the id — backend validates the firm scope
    expect(lastCall.minConfidence).toBe(0.8);
  });

  it('paginates against the filtered total', async () => {
    setupMocks();
    mocks.list.mockResolvedValue(
      listPage({
        total: 45,
        page: 1,
        items: [item({ id: 'q-2', documentId: 'doc-2', originalFilename: 'Trial balance.pdf' })],
      }),
    );
    renderRoute('/staff/review-queue');

    const user = await userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Next' }));
    expect(await screen.findByText('Page 2 of 3 · 45 documents')).toBeInTheDocument();
    expect(screen.getByText('Trial balance.pdf')).toBeInTheDocument();
    expect(mocks.list.mock.calls[mocks.list.mock.calls.length - 1]![0].page).toBe(1);
  });

  it('shows the empty state when the backend reports zero matches', async () => {
    setupMocks();
    mocks.list.mockResolvedValue(listPage({ items: [], total: 0 }));
    renderRoute('/staff/review-queue');

    expect(await screen.findByText('Queue is clear')).toBeInTheDocument();
  });

  it('surfaces a failed list load (403) with a retry, not a silent blank', async () => {
    setupMocks();
    // `http.ts` collapses server failures into a plain `Error` carrying the
    // server message — that is what react-query holds and the list row shows:
    mocks.list.mockRejectedValue(new Error('You don’t have permission to do this. Ask your firm admin to grant access.'));
    renderRoute('/staff/review-queue');

    expect(await screen.findByText(/permission/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Retry/ })).toBeInTheDocument();
  });
});

// ════ DETAIL — sections A–H + the review actions ════

describe('ReviewQueueDetailPage — the document review screen', () => {
  it('404s to "not in the queue" when the item is unknown to the firm', async () => {
    setupMocks({ withList: false });
    mocks.detail.mockRejectedValue(
      Object.assign(new Error('no queue item'), { response: { status: 404, data: {} } }),
    );
    renderRoute('/staff/review-queue/ghost');

    expect(await screen.findByText('Document not in the queue')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Back to queue' })).toBeInTheDocument();
  });

  it('renders the classification, alternatives, confidence and history sections', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');

    // D) classification result + its evidence:
    expect(await screen.findByText('CLASSIFIED')).toBeInTheDocument();
    expect(screen.getByText('signal: bank reconciliation')).toBeInTheDocument();
    // E) the AMBIGUOUS alternatives list (the pick list for corrections):
    expect(screen.getByText('Alternative matches (2)')).toBeInTheDocument();
    expect(screen.getByText(/W1A 1AA/)).toBeInTheDocument();
    // F) the two confidences stay separate, with the overall decision:
    expect(screen.getByText('Overall decision')).toBeInTheDocument();
    expect(screen.getByText('REVIEW_REQUIRED')).toBeInTheDocument();
    // G) the human-readable reason, raw tag form:
    expect(screen.getByText('LOW_MATCHING_CONFIDENCE')).toBeInTheDocument();
    // H) the sealed trail (the document_ prefix is stripped for display):
    expect(screen.getByText('review.claimed')).toBeInTheDocument();
    expect(screen.getByText('review.enqueued')).toBeInTheDocument();
  });

  it('renders the OCR text + metadata panels from the real payloads', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');

    // B) the combined OCR text (multi-line, so match the first line):
    expect(await screen.findByText(/Bank of Rivermill/)).toBeInTheDocument();
    expect(screen.getByText('native ×1')).toBeInTheDocument();
    // C) the extracted metadata fields (the name also appears in the
    //    suggested-client panel + the correction panel echoes the original,
    //    so count instead of a singlet):
    expect(screen.getAllByText('Rivermill Trading').length).toBeGreaterThanOrEqual(1);
    expect(screen.getAllByText('2025/26').length).toBeGreaterThanOrEqual(1);
    expect(screen.getAllByText('1250.00').length).toBeGreaterThanOrEqual(1);
  });

  it('claims a PENDING item (Open review) and rejects it', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Alternative matches (2)');

    const user = await userEvent.setup();

    // Open review → PENDING → IN_REVIEW:
    await user.click(screen.getByRole('button', { name: 'Open review' }));
    expect(await screen.findByText('Review opened')).toBeInTheDocument();
    expect(mocks.claim).toHaveBeenCalledWith('doc-1');

    // Reject with a reason → the REJECTED decision payload:
    await user.click(screen.getByRole('button', { name: 'Reject' }));
    await user.type(screen.getByLabelText('Reject reason'), 'not a valid record');
    await user.click(screen.getByRole('button', { name: 'Reject document' }));
    expect(mocks.decide).toHaveBeenCalledWith(
      'doc-1',
      expect.objectContaining({ decision: 'REJECTED', notes: 'not a valid record' }),
    );
  });

  it('CORRECTED requires at least one correction (client picked from the alternatives)', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Alternative matches (2)');

    const user = await userEvent.setup();

    // the save button is disabled with no correction:
    const save = screen.getByRole('button', { name: 'Save & mark corrected' });
    expect(save).toBeDisabled();

    // pick a different client (from the alternatives) → payload correct:
    const clientSelect = screen.getByLabelText('Correct the client');
    await user.selectOptions(clientSelect, 'c-2');
    await user.click(screen.getByRole('button', { name: 'Save & mark corrected' }));
    expect(mocks.decide).toHaveBeenCalledWith(
      'doc-1',
      expect.objectContaining({ decision: 'CORRECTED', assignedClientId: 'c-2' }),
    );
    // CORRECTED save resolves the filing location; with the default FILIED
    // mock it confirms the placement.
    expect(await screen.findByText('Document filed')).toBeInTheDocument();
  });

  it('approves (Confirm) and leaves the document', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Alternative matches (2)');

    const user = await userEvent.setup();
    await user.click(screen.getByRole('button', { name: 'Confirm and approve' }));
    expect(mocks.approve).toHaveBeenCalledWith('doc-1');
    // approve resolves the filing location; FILIED mock → 'Document filed'.
    expect(await screen.findByText('Document filed')).toBeInTheDocument();
  });

  it('enables approval from a resolved client even when the financial year is missing', async () => {
    setupMocks();
    mocks.metadata.mockResolvedValue({
      ...metadataResp(),
      metadata: { clientName: 'Rivermill Trading', totalAmount: '1250.00' }, // deliberately no financialYear
    });
    renderRoute('/staff/review-queue/doc-1');

    // Decoupled contract: approval is gated on a RESOLVED client (the item's
    // suggestion, c-1), not on the year. A missing year is a filing-time
    // EXCEPTION, but the safe category/type folders still organize the file.
    const approve = await screen.findByRole('button', { name: 'Confirm and approve' });
    expect(approve).toBeEnabled();
    expect(screen.getByText('Rivermill Trading / Working Papers / Reconciliation')).toBeInTheDocument();
    expect(screen.getByText(/Financial year is missing/)).toBeInTheDocument();
  });

  it('accepts a staff-corrected financial year when checking filing readiness', async () => {
    setupMocks();
    mocks.metadata.mockResolvedValue({
      ...metadataResp(),
      metadata: { clientName: 'Rivermill Trading', totalAmount: '1250.00' },
    });
    mocks.corrections.mockResolvedValue([
      ...correctionsResp(),
      {
        documentId: 'doc-1',
        field: 'financialYear',
        originalValue: null,
        correctedValue: '2026/27',
        correctedBy: 'u-1',
        reason: 'verified with client',
        version: 1,
        correctedAt: '2026-12-03T11:00:00Z',
      },
    ]);
    renderRoute('/staff/review-queue/doc-1');

    expect(await screen.findByRole('button', { name: 'Confirm and approve' })).toBeEnabled();
  });

  // ════ Phase 6 — the correction + filing panels ════

  it('edits a metadata field: saves the correction, shows the original preserved + history row', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Metadata correction');

    const user = await userEvent.setup();
    // The financial-year field prefills with the extracted original ('2025/26'):
    const input = screen.getByLabelText('Correct Financial year') as HTMLInputElement;
    expect(input.value).toBe('2025/26');
    await user.clear(input);
    await user.type(input, '2026/27');
    // 12 fields share the "Correct" label — scope the click to THIS field's card:
    const card = within(input.closest('.rq-meta-field') as HTMLElement);
    await user.click(card.getByRole('button', { name: 'Correct' }));

    expect(mocks.correct).toHaveBeenCalledWith(
      'doc-1',
      expect.objectContaining({ field: 'financialYear', value: '2026/27' }),
    );
    expect(await screen.findByText('Correction saved')).toBeInTheDocument();
    // the sealed correction row appears in the history panel (§7):
    expect(screen.getAllByText('REF-000').length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText('REF-111')).toBeInTheDocument();
  });

  it('surfaces an invalid correction (400) as a field-level error, not a crash', async () => {
    setupMocks();
    mocks.correct.mockRejectedValue(
      Object.assign(new Error('field not correctable'), { response: { status: 400, data: {} } }),
    );
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Metadata correction');

    const user = await userEvent.setup();
    const input = screen.getByLabelText('Correct Financial year') as HTMLInputElement;
    await user.type(input, '2026/27');
    const card = within(input.closest('.rq-meta-field') as HTMLElement);
    await user.click(card.getByRole('button', { name: 'Correct' }));

    expect(await screen.findByText('field not correctable')).toBeInTheDocument();
  });

  it('assigns an existing firm client through the correction form (never creates one)', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Alternative matches (2)');

    const user = await userEvent.setup();
    // The picker offers ONLY the firm's existing clients: the names resolve
    // from the server-side review facade (reviewApi.clients → the CLIENT_NAMES
    // mock), so c-2 "Crestfield Ltd" is offered and there is no create path.
    const clientSelect = screen.getByLabelText('Correct the client');
    expect(within(clientSelect.closest('.rq-filter') as HTMLElement).getByText('Crestfield Ltd')).toBeInTheDocument();
    await user.selectOptions(clientSelect, 'c-2');
    await user.click(screen.getByRole('button', { name: 'Save & mark corrected' }));

    expect(mocks.decide).toHaveBeenCalledWith(
      'doc-1',
      expect.objectContaining({ decision: 'CORRECTED', assignedClientId: 'c-2' }),
    );
    expect(await screen.findByText('Document filed')).toBeInTheDocument();
  });

  it('shows the filing status + final destination, and retries a failed filing', async () => {
    setupMocks();
    mocks.filingLocation.mockResolvedValue({
      ...filingLocationResp(),
      status: 'FAILED',
      finalFolderId: null,
      finalFolderPath: null,
      filedAt: null,
      lastError: 'Wasabi put failed (503)',
    });
    renderRoute('/staff/review-queue/doc-1');
    // the FAILED detail renders only once the filing query has resolved:
    expect(await screen.findByText('Last error: Wasabi put failed (503)')).toBeInTheDocument();

    const user = await userEvent.setup();
    await user.click(screen.getByRole('button', { name: 'Retry filing' }));
    expect(mocks.fileDocument).toHaveBeenCalledWith('doc-1', 'STAFF_ASSISTED');
    expect(await screen.findByText('Filing triggered')).toBeInTheDocument();
  });

  it('shows the empty filing state when no filing record exists yet (404)', async () => {
    setupMocks();
    // a 404 must be a genuine AxiosError for `apiStatusOf` to see it — a plain
    // Error (even with a bolted .response) is not recognized:
    mocks.filingLocation.mockRejectedValue(httpError(404, 'no filing record'));
    renderRoute('/staff/review-queue/doc-1');
    // the empty-state paragraph is longer than its opening phrase — match a prefix:
    expect(await screen.findByText(/No filing record yet/)).toBeInTheDocument();
  });
});

// ════ PRD v7.0 — the category-dependent document-type picker ════

describe('Correction form — category-dependent type options', () => {
  const typeOptionsOf = () => {
    const select = screen.getByLabelText('Correct the document type');
    const label = select.closest('label') as HTMLElement;
    return within(label).getAllByRole('option').map((o) => o.textContent);
  };

  it('offers only the types of the effective category (item category when nothing is corrected)', async () => {
    // the fixture item is RECONCILIATION / WORKING_PAPERS — the enum's
    // canonical pair — so the type picker is scoped to WORKING PAPERS:
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Correct the record');

    const options = typeOptionsOf();
    expect(options).toContain('RECONCILIATION');
    expect(options).toContain('TRIAL BALANCE');
    // a foreign-category type is not offered against WORKING PAPERS:
    expect(options).not.toContain('INVOICE');
    // "Keep" stays a separate, first option — not a type value:
    expect(options[0]).toContain('Keep RECONCILIATION');
    // the category select's Keep mirrors the item's category:
    expect((screen.getByLabelText('Correct the category').closest('label') as HTMLElement).textContent).toContain(
      'Keep WORKING PAPERS',
    );
  });

  it('changing the category re-scopes the type picker and the corrected pair saves', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Correct the record');

    const user = await userEvent.setup();
    await user.selectOptions(screen.getByLabelText('Correct the category'), 'COMPLIANCE OUTPUTS');
    // now only the two compliance types are offered:
    expect(typeOptionsOf()).toEqual(['Keep RECONCILIATION', 'VAT RETURN', 'TAX COMPUTATION']);

    await user.selectOptions(screen.getByLabelText('Correct the document type'), 'VAT RETURN');
    await user.click(screen.getByRole('button', { name: 'Save & mark corrected' }));
    expect(mocks.decide).toHaveBeenCalledWith(
      'doc-1',
      expect.objectContaining({
        decision: 'CORRECTED',
        assignedDocumentType: 'VAT_RETURN',
        assignedCategory: 'COMPLIANCE_OUTPUTS',
      }),
    );
    expect(await screen.findByText('Document filed')).toBeInTheDocument();
  });

  it('changing the category clears an incompatible picked type (a valid replacement is required)', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Correct the record');

    const user = await userEvent.setup();
    // pick a type first (compatible with the item's category):
    await user.selectOptions(screen.getByLabelText('Correct the document type'), 'RECONCILIATION');
    // move the category to a tier the type doesn't belong to:
    await user.selectOptions(screen.getByLabelText('Correct the category'), 'IDENTITY AML');
    // the picked type was cleared — the picker returns to "Keep" (empty value):
    expect((screen.getByLabelText('Correct the document type') as HTMLSelectElement).value).toBe('');
    expect(typeOptionsOf()).toEqual(['Keep RECONCILIATION', 'PASSPORT', 'DRIVING LICENCE', 'IDENTITY CARD', 'SELF CERTIFICATION']);

    // a category-only correction is still savable and posts NO type:
    await user.click(screen.getByRole('button', { name: 'Save & mark corrected' }));
    expect(mocks.decide).toHaveBeenCalledWith(
      'doc-1',
      expect.objectContaining({
        decision: 'CORRECTED',
        assignedDocumentType: null,
        assignedCategory: 'IDENTITY_AML',
      }),
    );
  });

  it('the original AI classification is preserved as the Keep options', async () => {
    setupMocks();
    renderRoute('/staff/review-queue/doc-1');
    await screen.findByText('Correct the record');
    // untouched form: both selects sit on "Keep …" and Save is disabled —
    // the original RECONCILIATION / WORKING PAPERS snapshot is the default.
    expect((screen.getByLabelText('Correct the document type') as HTMLSelectElement).value).toBe('');
    expect((screen.getByLabelText('Correct the category') as HTMLSelectElement).value).toBe('');
    expect(screen.getByRole('button', { name: 'Save & mark corrected' })).toBeDisabled();
  });
});

describe('the taxonomy mapping (PRD v7.0 — all 9 categories)', () => {
  it('every PRD category maps to at least one document type, and each type maps back to its category', () => {
    expect(REVIEW_CATEGORIES).toHaveLength(9);
    for (const category of REVIEW_CATEGORIES) {
      const scoped = reviewTypesForCategory(category);
      expect(scoped.length, `category ${category} has no types`).toBeGreaterThan(0);
      for (const t of scoped) {
        expect(REVIEW_TYPE_CATEGORY[t], `${t} must map back to ${category}`).toBe(category);
      }
    }
    // no type invented outside the enum / renamed values:
    expect(REVIEW_DOC_TYPES).toHaveLength(17);
    for (const t of REVIEW_DOC_TYPES) {
      expect(REVIEW_TYPE_CATEGORY[t]).toBeDefined();
    }
  });

  it('the initial PRD mapping is present as a subset of the preserved taxonomy', () => {
    const initialMapping: Record<string, string[]> = {
      IDENTITY_AML: ['PASSPORT', 'DRIVING_LICENCE', 'SELF_CERTIFICATION'],
      ENGAGEMENT_LETTERS: ['ENGAGEMENT_LETTER'],
      SOURCE_FINANCIAL_RECORDS: ['BANK_STATEMENT', 'INVOICE', 'PAYROLL'],
      COMPLIANCE_OUTPUTS: ['VAT_RETURN', 'TAX_COMPUTATION'],
      FILING_EVIDENCE: ['FILING_CONFIRMATION'],
      CLIENT_APPROVALS_SIGNATURES: ['SIGNED_APPROVAL'],
      WORKING_PAPERS: ['RECONCILIATION'],
      ADVICE_CORRESPONDENCE: ['ADVISORY_LETTER', 'EMAIL_CORRESPONDENCE'],
      INTERNAL_FIRM_RECORDS: ['FIRM_POLICY'],
    };
    for (const [category, types] of Object.entries(initialMapping)) {
      const scoped = reviewTypesForCategory(category);
      for (const t of types) {
        expect(scoped, `${category} should still offer ${t}`).toContain(t);
        expect(REVIEW_TYPE_CATEGORY[t]).toBe(category);
      }
    }
  });
});
