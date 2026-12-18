import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FirmRecycleBin } from './FirmRecycleBin';

const mocks = vi.hoisted(() => ({
  firmRecycleBin: vi.fn(),
  firmSettings: vi.fn(),
  restoreAllRecycleBin: vi.fn(),
  purgeAllRecycleBin: vi.fn(),
  toastPush: vi.fn(),
}));

vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return {
    ...actual,
    filesApi: {
      ...actual.filesApi,
      firmRecycleBin: mocks.firmRecycleBin,
      firmSettings: mocks.firmSettings,
      restoreAllRecycleBin: mocks.restoreAllRecycleBin,
      purgeAllRecycleBin: mocks.purgeAllRecycleBin,
    },
  };
});

vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { hasPermission: () => boolean }) => unknown) =>
    selector({ hasPermission: () => true }),
}));

vi.mock('../../components/ui', () => ({
  ConfirmModal: ({
    open,
    onClose,
    onConfirm,
    title,
    confirmLabel,
  }: {
    open: boolean;
    onClose: () => void;
    onConfirm: () => void;
    title: string;
    confirmLabel: string;
  }) =>
    open ? (
      <div role="dialog" aria-label={title}>
        <button type="button" onClick={onClose}>Cancel</button>
        <button type="button" onClick={onConfirm}>{confirmLabel}</button>
      </div>
    ) : null,
  useToast: () => ({ push: mocks.toastPush }),
}));

vi.mock('../onboarding/Onboarding', () => ({
  Art: ({ name }: { name: string }) => <span aria-label={name} />,
}));

afterEach(cleanup);

function renderRecycleBin() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter>
        <FirmRecycleBin />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe('FirmRecycleBin selected actions', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mocks.firmRecycleBin.mockResolvedValue({
      items: [
        {
          documentId: 'doc-1',
          clientFileId: 'client-file-1',
          originalName: 'first.pdf',
          deletedAt: new Date(Date.now() - 2 * 24 * 60 * 60 * 1000).toISOString(),
          clientName: 'Client One',
          clientFileName: 'Default File',
          deletedByName: 'Akash',
          retentionUntil: null,
        },
        {
          documentId: 'doc-2',
          clientFileId: 'client-file-1',
          originalName: 'second.pdf',
          deletedAt: new Date(Date.now() - 45 * 24 * 60 * 60 * 1000).toISOString(),
          clientName: 'Client One',
          clientFileName: 'Default File',
          deletedByName: 'Akash',
          retentionUntil: null,
        },
      ],
      totalElements: 2,
      page: 0,
      size: 20,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    });
    mocks.firmSettings.mockResolvedValue({ recycleBinRecoveryDays: 30 });
    mocks.restoreAllRecycleBin.mockResolvedValue({
      restored: 1,
      skippedRetention: 0,
      skippedNoWriteAccess: 0,
    });
    mocks.purgeAllRecycleBin.mockResolvedValue({
      purged: 1,
      skippedRetention: 0,
      skippedNoWriteAccess: 0,
      skippedRecoveryWindow: 0,
    });
  });

  it('shows loading before showing any empty state', async () => {
    mocks.firmRecycleBin.mockReturnValueOnce(new Promise(() => {}));
    renderRecycleBin();
    expect(await screen.findByRole('status', { name: 'Loading deleted items' })).toBeInTheDocument();
    expect(screen.queryByText('Recycle bin is empty')).not.toBeInTheDocument();
  });

  it('shows Restore Selected only after selection and restores only selected document IDs', async () => {
    renderRecycleBin();

    expect(await screen.findByText('Deleted items (2)')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Restore Selected' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Delete Selected' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Restore all' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Delete all' })).toBeInTheDocument();

    fireEvent.click(screen.getByRole('checkbox', { name: 'Select first.pdf' }));
    fireEvent.click(screen.getByRole('button', { name: 'Restore Selected' }));

    const dialog = await screen.findByRole('dialog', { name: 'Restore 1 selected item?' });
    fireEvent.click(within(dialog).getByRole('button', { name: 'Restore Selected' }));

    await waitFor(() => {
      expect(mocks.restoreAllRecycleBin).toHaveBeenCalledWith(['doc-1']);
    });
  });

  it('permanently deletes only selected document IDs', async () => {
    renderRecycleBin();
    await screen.findByText('Deleted items (2)');

    fireEvent.click(screen.getByRole('checkbox', { name: 'Select second.pdf' }));
    fireEvent.click(screen.getByRole('button', { name: 'Delete Selected' }));
    expect(mocks.purgeAllRecycleBin).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', {name: 'Delete permanently'}));

    await waitFor(() => {
      expect(mocks.purgeAllRecycleBin).toHaveBeenCalledWith(['doc-2']);
    });
  });

  it('submits the selected item for server eligibility checks after confirmation', async () => {
    renderRecycleBin();
    await screen.findByText('Deleted items (2)');

    const checkbox = screen.getByRole('checkbox', { name: 'Select first.pdf' });
    fireEvent.click(checkbox);
    const row = checkbox.closest('.fd-rb-row');
    expect(row).not.toHaveTextContent('Recover by —');

    fireEvent.click(screen.getByRole('button', { name: 'Delete Selected' }));
    expect(mocks.purgeAllRecycleBin).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', {name: 'Delete permanently'}));
    await waitFor(() => {
      expect(mocks.purgeAllRecycleBin).toHaveBeenCalledWith(['doc-1']);
    });
  });

  it('asks for confirmation before permanently deleting all eligible items', async () => {
    mocks.firmRecycleBin.mockResolvedValueOnce({
      items: [{
        documentId: 'fresh-doc',
        clientFileId: 'client-file-1',
        originalName: 'fresh.pdf',
        deletedAt: new Date().toISOString(),
        clientName: 'Client One',
        clientFileName: 'Default File',
        deletedByName: 'Akash',
        retentionUntil: null,
      }],
      totalElements: 1,
      page: 0,
      size: 20,
      totalPages: 1,
      hasNext: false,
      hasPrevious: false,
    });
    renderRecycleBin();
    await screen.findByText('Deleted items (1)');

    fireEvent.click(screen.getByRole('button', { name: 'Delete all' }));
    expect(mocks.purgeAllRecycleBin).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', {name: 'Delete permanently'}));
    await waitFor(() => {
      expect(mocks.purgeAllRecycleBin).toHaveBeenCalledWith(undefined);
    });
  });
});
