import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import StaffDashboard from './StaffDashboard';

const clientsApi = vi.hoisted(() => ({
  myClients: vi.fn(),
}));
const filesApi = vi.hoisted(() => ({
  clientFiles: vi.fn(),
  documents: vi.fn(),
}));
const reviewApi = vi.hoisted(() => ({
  list: vi.fn(),
}));
const captureApi = vi.hoisted(() => ({
  captureLog: vi.fn(),
}));

vi.mock('../../lib/api/clients', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/clients')>();
  return { ...actual, clientsApi };
});
vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return { ...actual, filesApi };
});
vi.mock('../../lib/api/review', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/review')>();
  return { ...actual, reviewApi };
});
vi.mock('../../lib/api/capture', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/capture')>();
  return { ...actual, captureApi };
});
vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { user?: { firstName?: string; email?: string } }) => unknown) =>
    selector({ user: { firstName: 'Oliver', email: 'oliver@firm.co.uk' } }),
}));
vi.mock('../onboarding/Onboarding', () => ({
  Art: ({ name }: { name: string }) => <img alt={name} />,
}));

afterEach(cleanup);

function renderDashboard() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter([{ path: '/staff', element: <StaffDashboard /> }], {
    initialEntries: ['/staff'],
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
}

describe('StaffDashboard (Sprint 2 card-based layout, Figma 71:13)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    reviewApi.list.mockResolvedValue({ items: [], clientNames: {}, total: 0, page: 0, size: 1 });
    captureApi.captureLog.mockResolvedValue([
      {
        documentId: 'd-1',
        originalName: 'Q2 trial balance.pdf',
        source: 'connector_import',
        uploadedBy: null,
        capturedAt: '2026-12-02T09:30:00Z',
        status: 'CAPTURED',
      },
    ]);
    clientsApi.myClients.mockResolvedValue([
      { clientId: 'c-1', name: 'Rivermill Trading', status: 'ACTIVE', permission: 'direct' },
      { clientId: 'c-2', name: 'Crestfield Ltd', status: 'ACTIVE', permission: 'work_group' },
    ]);
    filesApi.clientFiles.mockResolvedValue([
      { id: 'cf-1', clientId: 'c-1', name: 'Default File - Rivermill Trading', matterRef: 'DEFAULT' },
    ]);
    filesApi.documents.mockResolvedValue([
      {
        id: 'doc-1',
        clientFileId: 'cf-1',
        originalName: 'VAT return Q3.pdf',
        status: 'RECEIVED',
        deletedAt: null,
        uploadedAt: '2026-12-01T00:00:00Z',
      },
    ]);
  });

  it('renders all six assignments with links to their client pages', async () => {
    const clients = Array.from({ length: 6 }, (_, i) => ({
      clientId: 'client-' + i, name: 'Client ' + i, status: 'ACTIVE', permission: 'direct',
    }));
    clientsApi.myClients.mockResolvedValue(clients);
    renderDashboard();
    expect(await screen.findByText('6 assigned')).toBeInTheDocument();
    expect(screen.queryByText(/^(sign|log) out$/i)).not.toBeInTheDocument();
    for (const client of clients) {
      expect(screen.getByRole('link', { name: client.name })).toHaveAttribute('href', '/clients/' + client.clientId);
    }
  });

  it('shows the assigned-client count, all client cards and recent documents', async () => {
    renderDashboard();

    // My clients panel: live count pill, and both assigned clients.
    expect(await screen.findByText('2 assigned')).toBeInTheDocument();
    expect(screen.getByText('Rivermill Trading')).toBeInTheDocument();
    expect(screen.getByText('Direct assignment')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Crestfield Ltd' })).toHaveAttribute('href', '/clients/c-2');
    expect(screen.getByText('Work Group assignment')).toBeInTheDocument();

    // Recent documents: the caller's granted-file document, linked into Smart Drive.
    const doc = await screen.findByText('VAT return Q3.pdf');
    expect(doc.closest('a')).toHaveAttribute('href', '/files/cf-1?document=doc-1');

    // Header actions: sign out + open the Sprint 4 review queue (Sprint 6:
    // the count pill is live from the capture facade).
    expect(screen.getByRole('link', { name: /Open review queue/ })).toHaveAttribute(
      'href',
      '/staff/review-queue',
    );
    expect(reviewApi.list).toHaveBeenCalledWith({ size: 1 });

    // F3.2 "capture log highlights": the recent-captures card shows the
    // mocked capture with its channel label.
    expect(await screen.findByText('Q2 trial balance.pdf')).toBeInTheDocument();
    expect(screen.getByText('Connector capture')).toBeInTheDocument();
    expect(captureApi.captureLog).toHaveBeenCalledWith(5);

    // Assigned-work card renders the to-do / in-progress task blocks.
    expect(screen.getByText('Review bank reconciliation')).toBeInTheDocument();
    expect(screen.getByText('Due 20 November')).toBeInTheDocument();
  });

  it('shows empty states for a staff member with no assignments', async () => {
    clientsApi.myClients.mockResolvedValue([]);
    filesApi.clientFiles.mockResolvedValue([]);
    renderDashboard();

    expect(await screen.findByText(/No clients assigned yet/)).toBeInTheDocument();
    // Zero client files → the recent-documents query is disabled, so the
    // zero-state renders as "No documents yet."
    expect(screen.getByText(/No documents yet/)).toBeInTheDocument();
    expect(filesApi.documents).not.toHaveBeenCalled();
  });
});
