import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ReviewQueueDetailPage, ReviewQueuePage } from './QuickReview';
import {
  enqueueReviewItem,
  getReviewQueue,
  resetReviewQueue,
  type ReviewQueueItem as SampleItem,
} from './reviewQueueData';

// The toasts are the only screen-level notification surface the pages use;
// stub them so we can assert outcomes without rendering the provider stack.
const toastPush = vi.hoisted(() => vi.fn());
vi.mock('../../components/ui', () => ({
  useToast: () => ({ push: toastPush }),
  // The live error panel; a plain alert so assertions stay simple.
  ErrorNotice: ({ title, message, onRetry }: {
    title: string;
    message?: string;
    onRetry?: () => void;
  }) => (
    <div role="alert">
      <span>{title}</span>
      {message ? <p>{message}</p> : null}
      {onRetry ? <button type="button" onClick={onRetry}>Try again</button> : null}
    </div>
  ),
}));

// Sprint 6: the LIVE frames call captureApi over `../../lib/api/http` — mock
// that module and hand each test the responses it wants. The PREVIEW frames
// never call it (the sample store in reviewQueueData is their only data
// source).
const { get, post } = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
}));
vi.mock('../../lib/api/http', () => ({ get, post }));

/** A PENDING queue item with every field the live detail frame renders. */
function liveItem(partial: Partial<LiveItem> & Pick<LiveItem, 'id' | 'documentId' | 'originalFilename'>): LiveItem {
  const defaults: Omit<LiveItem, 'id' | 'documentId' | 'originalFilename'> = {
    documentType: null,
    category: null,
    metadata: '{}',
    classificationConfidence: 0.81,
    clientMatchingConfidence: 0.94,
    suggestedClientId: null,
    reviewReason: 'REVIEW_REQUIRED: confirm document type',
    status: 'PENDING',
    assignedClientId: null,
    assignedDocumentType: null,
    assignedCategory: null,
    reviewerUserId: null,
    reviewNotes: null,
    enqueuedAt: null,
    reviewedAt: null,
    updatedAt: null,
  };
  // `partial` carries the three required keys, `defaults` every remaining
  // field — the cast is a compile-time note, not a value change.
  return { ...defaults, ...partial } as LiveItem;
}
type LiveItem = import('../../lib/api/capture').ReviewQueueItem;

/** A sample (preview-mode) item with every field the preview frames use. */
function sample(partial: Partial<SampleItem> & Pick<SampleItem, 'id' | 'fileName'>): SampleItem {
  return {
    client: 'Rivermill Trading',
    confidence: '80%',
    reason: 'Confirm document type',
    folder: 'Working papers',
    format: 'PDF document',
    chip: 'PDF',
    ...partial,
  };
}

/** The queue ships with NO static rows — tests enqueue what they need. */
function item(partial: Partial<SampleItem> & Pick<SampleItem, 'id' | 'fileName'>): SampleItem {
  return sample(partial);
}

function renderRoute(path: string, preview = false) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter initialEntries={[path]}>
        <Routes>
          <Route path="/staff/quick-review" element={<ReviewQueuePage preview={preview} />} />
          <Route
            path="/staff/quick-review/:docId"
            element={<ReviewQueueDetailPage preview={preview} />}
          />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

/** Point the mocked API at one queue item: detail + pending list. */
function mockDetailAndPending(item: LiveItem) {
  vi.mocked(get).mockImplementation(async (url) => {
    if (url.includes('/review-queue/pending')) return [item];
    if (url.includes('/filing-location')) {
      // No placement record yet — the frame shows "Filing is pending an
      // explicit trigger" until the file POST lands.
      return {
        documentId: item.documentId,
        status: 'PENDING',
        finalFolderId: null,
        finalFolderPath: null,
        financialYear: null,
        method: null,
        originalStorageKey: null,
        filedAt: null,
        lastError: null,
      };
    }
    if (url.includes('/review-queue/')) {
      return {
        item,
        confidenceRecord: {
          documentId: item.documentId,
          classificationConfidence: item.classificationConfidence,
          clientMatchingConfidence: item.clientMatchingConfidence,
          overallDecision: 'REVIEW_REQUIRED',
          reasons: [item.reviewReason ?? 'review required'],
          reviewStatus: item.status,
          suggestedClientId: item.suggestedClientId,
          assignedClientId: item.assignedClientId,
        },
      };
    }
    throw new Error(`unexpected GET ${url}`);
  });
}

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

describe('Sprint 4 — Staff review queue (Figma 671:676)', () => {
  beforeEach(() => {
    resetReviewQueue();
  });

  // ── Preview mode: the sample store, inert actions, zero backend calls ──

  describe('preview frame (sample store)', () => {
    it('shows the empty state until real review items arrive', () => {
      renderRoute('/staff/quick-review', true);

      expect(screen.getByText('0 documents awaiting review')).toBeInTheDocument();
      expect(screen.getByText('Queue is clear')).toBeInTheDocument();
    });

    it('lists enqueued documents with their review reasons', () => {
      enqueueReviewItem(item({ id: 'a', fileName: 'Bank reconciliation.xlsx', reason: 'Check filing folder', chip: 'XLS', confidence: '72%', docType: 'Bank reconciliation' }));
      enqueueReviewItem(item({ id: 'b', fileName: 'Trial balance.pdf', confidence: '81%' }));
      enqueueReviewItem(item({ id: 'c', fileName: 'Year-end working paper.docx', reason: 'Check reporting period', chip: 'DOC', confidence: '76%', docType: 'Working paper' }));
      renderRoute('/staff/quick-review', true);

      expect(screen.getByText('3 documents awaiting review')).toBeInTheDocument();
      expect(screen.getByText('Check filing folder')).toBeInTheDocument();
      expect(screen.getByText('Confirm document type')).toBeInTheDocument();
      expect(screen.getByText('Check reporting period')).toBeInTheDocument();
      const rows = screen.getAllByRole('link', { name: /View →/ });
      expect(rows).toHaveLength(3);
    });

    it('shows the correct-classification view for an unclassified document', () => {
      enqueueReviewItem(sample({ id: 'trial-balance', fileName: 'Trial balance.pdf' }));
      renderRoute('/staff/quick-review/trial-balance', true);

      expect(screen.getByRole('heading', { name: 'Correct classification' })).toBeInTheDocument();
      expect(screen.getByText('Select a type below')).toBeInTheDocument();
      expect(screen.getByText('Trial balance.pdf')).toBeInTheDocument();
      expect(screen.getByRole('link', { name: 'Cancel · back to queue' })).toBeInTheDocument();
    });

    it('classifying a document switches it into the review-and-file view', async () => {
      enqueueReviewItem(sample({ id: 'trial-balance', fileName: 'Trial balance.pdf' }));
      renderRoute('/staff/quick-review/trial-balance', true);
      const user = await userEvent.setup();
      await user.click(screen.getByRole('button', { name: 'Trial balance' }));

      // The detail now renders as "Review and file" with a confirm action.
      expect(screen.getByRole('heading', { name: 'Review and file' })).toBeInTheDocument();
      expect(screen.getByText('Ready to file')).toBeInTheDocument();
      expect(screen.getByRole('button', { name: 'Confirm and file' })).toBeInTheDocument();
      expect(toastPush).toHaveBeenCalledWith(
        'success',
        'Classification updated',
        expect.stringContaining('recorded as Trial balance'),
      );
    });

    it('confirming and filing removes the document and toasts success', async () => {
      enqueueReviewItem(sample({ id: 'trial-balance', fileName: 'Trial balance.pdf' }));
      enqueueReviewItem(sample({ id: 'year-end-working-paper', fileName: 'Year-end working paper.docx', docType: 'Working paper', chip: 'DOC' }));
      renderRoute('/staff/quick-review/year-end-working-paper', true);

      expect(screen.getByRole('heading', { name: 'Review and file' })).toBeInTheDocument();
      const user = await userEvent.setup();
      await user.click(screen.getByRole('button', { name: 'Confirm and file' }));

      expect(toastPush).toHaveBeenCalledWith(
        'success',
        'Document filed',
        expect.stringContaining('Year-end working paper.docx'),
      );
      // The filed document leaves the queue; the other one stays.
      expect(getReviewQueue()).toHaveLength(1);
      expect(getReviewQueue()[0].id).toBe('trial-balance');
    });

    it('shows a not-found panel for documents outside the queue', () => {
      renderRoute('/staff/quick-review/does-not-exist', true);
      expect(screen.getByText('Document not in the queue')).toBeInTheDocument();
    });
  });

  // ── Live mode: the capture-service review facade (Sprint 6) ─────────────

  describe('live frame (capture service)', () => {
    it('lists the firm’s open queue items', async () => {
      vi.mocked(get).mockResolvedValue([
        liveItem({
          id: 'rq-1',
          documentId: 'd-1',
          originalFilename: 'Trial balance.pdf',
          classificationConfidence: 0.81,
        }),
        liveItem({
          id: 'rq-2',
          documentId: 'd-2',
          originalFilename: 'Year-end working paper.docx',
          reviewReason: 'REVIEW_REQUIRED: check filing folder',
          classificationConfidence: 0.76,
        }),
      ]);
      renderRoute('/staff/quick-review');

      expect(await screen.findByText('2 documents awaiting review')).toBeInTheDocument();
      expect(screen.getByText('Trial balance.pdf')).toBeInTheDocument();
      expect(screen.getByText('Year-end working paper.docx')).toBeInTheDocument();
      expect(screen.getByText('check filing folder')).toBeInTheDocument();
      const rows = screen.getAllByRole('link', { name: /View →/ });
      expect(rows).toHaveLength(2);
    });

    it('shows an empty live queue', async () => {
      vi.mocked(get).mockResolvedValue([]);
      renderRoute('/staff/quick-review');

      expect(await screen.findByText('0 documents awaiting review')).toBeInTheDocument();
      expect(screen.getByText('Queue is clear')).toBeInTheDocument();
    });

    it('opens the unclassified detail as "Correct classification"', async () => {
      const qItem = liveItem({
        id: 'rq-1',
        documentId: 'd-1',
        originalFilename: 'Trial balance.pdf',
        classificationConfidence: 0.81,
        clientMatchingConfidence: 0.94,
      });
      mockDetailAndPending(qItem);
      renderRoute('/staff/quick-review/d-1');

      expect(await screen.findByRole('heading', { name: 'Correct classification' })).toBeInTheDocument();
      expect(screen.getByText('Select a type below')).toBeInTheDocument();
      expect(screen.getByText('Trial balance.pdf')).toBeInTheDocument();
      expect(screen.getByRole('link', { name: 'Cancel · back to queue' })).toBeInTheDocument();
    });

    it('stages a type correction and flips the frame into "Review and file"', async () => {
      const qItem = liveItem({
        id: 'rq-1',
        documentId: 'd-1',
        originalFilename: 'Trial balance.pdf',
        classificationConfidence: 0.81,
      });
      mockDetailAndPending(qItem);
      renderRoute('/staff/quick-review/d-1');
      const user = await userEvent.setup();
      await user.click(await screen.findByRole('button', { name: 'Trial Balance' }));

      expect(screen.getByRole('heading', { name: 'Review and file' })).toBeInTheDocument();
      expect(screen.getByText('Ready to file')).toBeInTheDocument();
      expect(screen.getByRole('button', { name: 'Confirm and file' })).toBeInTheDocument();
      expect(toastPush).toHaveBeenCalledWith(
        'success',
        'Classification updated',
        expect.stringContaining('recorded as Trial Balance'),
      );
    });

    it('confirm-and-file records the decision, triggers filing and navigates back', async () => {
      const qItem = liveItem({
        id: 'rq-1',
        documentId: 'd-1',
        originalFilename: 'Trial balance.pdf',
        classificationConfidence: 0.81,
      });
      mockDetailAndPending(qItem);
      vi.mocked(post).mockImplementation(async (url) => {
        if (url.includes('/decision')) return { ...qItem, status: 'CORRECTED' as const, assignedDocumentType: 'TRIAL_BALANCE' };
        if (url.includes('/file')) {
          return {
            documentId: qItem.documentId,
            status: 'FILIED',
            finalFolderId: 'folder-1',
            finalFolderPath: 'Clients/ABC Limited/Year-end/Working papers',
            financialYear: 'FY 2025',
            method: 'STAFF_ASSISTED',
            reason: null,
          };
        }
        throw new Error(`unexpected POST ${url}`);
      });
      renderRoute('/staff/quick-review/d-1');
      const user = await userEvent.setup();
      await user.click(await screen.findByRole('button', { name: 'Trial Balance' }));
      await user.click(screen.getByRole('button', { name: 'Confirm and file' }));

      expect(toastPush).toHaveBeenCalledWith(
        'success',
        'Document filed',
        expect.stringContaining('Trial balance.pdf'),
      );
      // A CORRECTED decision carries the overridden type; the file trigger
      // is the STAFF_ASSISTED method.
      expect(post).toHaveBeenCalledWith(
        expect.stringContaining('/decision'),
        { decision: 'CORRECTED', assignedDocumentType: 'TRIAL_BALANCE' },
      );
      expect(post).toHaveBeenCalledWith(
        expect.stringContaining('/file'),
        { method: 'STAFF_ASSISTED' },
      );
    });
  });
});
