import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import StaffClientDetail from './StaffClientDetail';

const clientsApi = vi.hoisted(() => ({
  myClients: vi.fn(),
  dedicatedFile: vi.fn(),
}));
const filesApi = vi.hoisted(() => ({
  documents: vi.fn(),
}));

vi.mock('../../lib/api/clients', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/clients')>();
  return { ...actual, clientsApi };
});
vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return { ...actual, filesApi };
});
vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { user?: { tenantId?: string; firmId?: string; id?: string } }) => unknown) =>
    selector({ user: { tenantId: 't1', firmId: 'f1', id: 'u1' } }),
}));
vi.mock('../onboarding/Onboarding', () => ({
  Art: ({ name }: { name: string }) => <img alt={name} />,
}));

afterEach(cleanup);

function renderDetail(clientId: string) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter([{ path: '/clients/:clientId', element: <StaffClientDetail /> }], {
    initialEntries: [`/clients/${clientId}`],
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>,
  );
}

const DOC = {
  id: 'doc-1',
  clientFileId: 'cf-1',
  folderId: 'folder-1',
  originalName: 'VAT return.pdf',
  status: 'REQUESTED',
  deletedAt: null,
  uploadedAt: '2026-12-01T00:00:00Z',
} as never;

describe('StaffClientDetail (STAFF view of /clients/:clientId)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    clientsApi.myClients.mockResolvedValue([
      { clientId: 'c-1', name: 'Rivermill Trading', status: 'ACTIVE', permission: 'direct' },
    ]);
    clientsApi.dedicatedFile.mockResolvedValue({
      id: 'cf-1',
      name: 'Default File - Rivermill Trading',
      matterRef: 'DEFAULT',
      createdAt: '2026-11-30T00:00:00Z',
      folders: [
        { id: 'folder-1', name: 'Working papers', parentId: null, path: 'Working papers', sortOrder: 0 },
      ],
    });
    filesApi.documents.mockResolvedValue([DOC]);
  });

  it('shows the client name/status from my-clients, the dedicated file, folder counts and doc status', async () => {
    renderDetail('c-1');

    // Name + status come from the caller's own grant list, not the record fetch.
    expect(await screen.findByText('Rivermill Trading')).toBeInTheDocument();
    expect(screen.getByText('ACTIVE')).toBeInTheDocument();

    // The dedicated client file section with an in-drive deep link.
    expect(await screen.findByText('Default File - Rivermill Trading')).toBeInTheDocument();
    const openInDrive = screen.getByRole('link', { name: 'Open in Drive' });
    expect(openInDrive).toHaveAttribute('href', '/files/cf-1');

    // Folder row with the live document count from /documents.
    expect(await screen.findByText('Working papers')).toBeInTheDocument();
    expect(screen.getByText(/Working papers · 1 document/)).toBeInTheDocument();

    // Document summary: one live doc in status REQUESTED.
    expect(screen.getByText(/1 document in this client file/)).toBeInTheDocument();
    expect(screen.getByText('Requested · 1')).toBeInTheDocument();
  });

  it('refuses a client that is NOT in the caller\'s grant list (no record fetch)', async () => {
    renderDetail('c-unknown');

    expect(await screen.findByText("You don't have access to this client")).toBeInTheDocument();
    // No dedicated-file fetch for an unauthorized client id.
    expect(clientsApi.dedicatedFile).not.toHaveBeenCalled();
    const back = screen.getByRole('link', { name: '← Back to dashboard' });
    expect(back).toHaveAttribute('href', '/staff');
  });
});
