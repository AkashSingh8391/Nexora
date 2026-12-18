import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import FirmDashboard from './FirmDashboard';

const mocks = vi.hoisted(() => ({
  authGet: vi.fn(),
  documents: vi.fn(),
  inboxDocuments: vi.fn(),
  reviewQueue: vi.fn(),
}));

vi.mock('../../lib/api/authClient', () => ({
  authClient: { get: mocks.authGet },
}));

vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return {
    ...actual,
    filesApi: {
      ...actual.filesApi,
      documents: mocks.documents,
      inboxDocuments: mocks.inboxDocuments,
    },
  };
});

vi.mock('../../lib/api/review', () => ({
  reviewApi: { list: mocks.reviewQueue },
}));

vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { user: object; hasPermission: () => boolean }) => unknown) =>
    selector({
      user: { id: 'user-1', tenantId: 'tenant-1', firmId: 'firm-1' },
      hasPermission: () => true,
    }),
}));

vi.mock('./SelectFilesModal', () => ({ default: () => null }));
vi.mock('../onboarding/Onboarding', () => ({
  Art: ({ name }: { name: string }) => <span aria-label={name} />,
}));

afterEach(cleanup);

function renderDashboard() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter>
        <FirmDashboard />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

function document(id: string, clientFileId: string, deletedAt: string | null = null) {
  return {
    id,
    clientFileId,
    folderId: null,
    filename: `${id}.pdf`,
    originalName: `${id}.pdf`,
    mimeType: 'application/pdf',
    sizeBytes: 100,
    sha256: null,
    version: 1,
    isLatest: true,
    uploadedBy: 'user-1',
    uploadedAt: '2026-12-01T00:00:00Z',
    deletedAt,
    retentionUntil: null,
    retentionTimezone: null,
  };
}

describe('FirmDashboard document metric', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.authGet.mockResolvedValue({
      data: [
        { id: 'file-1', name: 'Client file one', clientId: 'client-1', matterRef: 'A', createdAt: '' },
        { id: 'file-2', name: 'Client file two', clientId: 'client-2', matterRef: 'B', createdAt: '' },
      ],
    });
    mocks.documents.mockImplementation((clientFileId: string) =>
      Promise.resolve(
        clientFileId === 'file-1'
          ? [...Array.from({ length: 6 }, (_, index) => document(`one-${index}`, clientFileId)), document('deleted', clientFileId, '2026-12-02T00:00:00Z')]
          : Array.from({ length: 4 }, (_, index) => document(`two-${index}`, clientFileId)),
      ),
    );
    mocks.inboxDocuments.mockResolvedValue([]);
    mocks.reviewQueue.mockResolvedValue({ items: [], total: 0 });
  });

  it('shows the live total of non-deleted documents across all client files', async () => {
    renderDashboard();

    const metric = screen.getByText('Documents').closest('article');
    expect(metric).not.toBeNull();
    expect(await within(metric!).findByText('10')).toBeInTheDocument();
  });

  it('shows zero when the firm has no client files', async () => {
    mocks.authGet.mockResolvedValue({ data: [] });
    renderDashboard();

    const metric = screen.getByText('Documents').closest('article');
    expect(metric).not.toBeNull();
    expect(await within(metric!).findByText('0')).toBeInTheDocument();
    expect(mocks.documents).not.toHaveBeenCalled();
  });

  it('counts queue documents only once when inbox rows duplicate them', async () => {
    mocks.reviewQueue.mockResolvedValue({
      total: 3,
      items: ['doc-1', 'doc-2', 'doc-3'].map((documentId) => ({
        documentId,
        originalFilename: `${documentId}.pdf`,
        assignedClientName: 'Test client',
        suggestedClientName: null,
        status: 'PENDING',
        enqueuedAt: '2026-12-01T00:00:00Z',
        updatedAt: null,
      })),
    });
    mocks.inboxDocuments.mockResolvedValue(
      ['doc-1', 'doc-2', 'doc-3'].map((id) => ({
        id,
        originalName: `${id}.pdf`,
        uploadedAt: '2026-12-01T00:00:00Z',
        matching: { reviewStatus: null },
      })),
    );

    renderDashboard();

    const metric = screen.getByText('Awaiting review').closest('button');
    expect(metric).not.toBeNull();
    expect(await within(metric!).findByText('3')).toBeInTheDocument();
    const reviewSection = screen.getByRole('heading', { name: 'Review queue' }).closest('section');
    expect(reviewSection).not.toBeNull();
    expect(within(reviewSection!).getAllByText(/\.pdf$/)).toHaveLength(3);
  });

  it('does not include inbox-only documents in the awaiting review count', async () => {
    mocks.reviewQueue.mockResolvedValue({
      total: 1,
      items: [{
        documentId: 'queue-doc',
        originalFilename: 'queue-doc.pdf',
        assignedClientName: 'Test client',
        suggestedClientName: null,
        status: 'PENDING',
        enqueuedAt: '2026-12-01T00:00:00Z',
        updatedAt: null,
      }],
    });
    mocks.inboxDocuments.mockResolvedValue([{
      id: 'inbox-doc',
      originalName: 'inbox-doc.pdf',
      uploadedAt: '2026-12-01T00:00:00Z',
      matching: { reviewStatus: null },
    }]);

    renderDashboard();

    const metric = screen.getByText('Awaiting review').closest('button');
    expect(metric).not.toBeNull();
    expect(await within(metric!).findByText('1')).toBeInTheDocument();
  });
});
