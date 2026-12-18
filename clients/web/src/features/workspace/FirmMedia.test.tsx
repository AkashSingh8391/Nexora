import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FirmVideos } from './FirmMedia';

const api = vi.hoisted(() => ({
  clientFiles: vi.fn(),
  folders: vi.fn(),
  mediaDocuments: vi.fn(),
  previewBlob: vi.fn(),
  moveDocument: vi.fn(),
  duplicateDocument: vi.fn(),
  deleteDocument: vi.fn(),
}));

vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return { ...actual, filesApi: { ...actual.filesApi, ...api } };
});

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
vi.mock('../files/DocumentPreviewWorkspace', () => ({
  default: ({ doc, onClose }: { doc: { originalName: string }; onClose: () => void }) => (
    <div role="dialog" aria-label={`Preview ${doc.originalName}`}>
      <button type="button" onClick={onClose}>Close preview</button>
    </div>
  ),
}));
vi.mock('../files/FolderDestinationBrowser', () => ({
  default: ({
    mode,
    docs,
    onConfirm,
  }: {
    mode: 'move' | 'copy';
    docs: { docId: string; clientFileId: string; docName: string }[];
    onConfirm: (dest: { clientFileId: string; folderId: string }) => void;
  }) => (
    <div role="dialog" aria-label={`${mode} ${docs[0].docName}`}>
      <button
        type="button"
        onClick={() => onConfirm({ clientFileId: docs[0].clientFileId, folderId: 'folder-1' })}
      >
        Confirm {mode}
      </button>
    </div>
  ),
}));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

const mediaDocument = {
  documentId: 'document-1',
  clientFileId: 'client-file-1',
  clientFileName: 'Client File - Test',
  folderPath: 'Media/Videos',
  originalName: 'sample.mp4',
  mimeType: 'video/mp4',
  sizeBytes: 1024,
  version: 1,
  uploadedAt: '2026-12-01T00:00:00Z',
};

function renderVideos() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <MemoryRouter>
        <FirmVideos />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe('FirmVideos file actions', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:sample-video');
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => undefined);
    api.clientFiles.mockResolvedValue([]);
    api.folders.mockResolvedValue([]);
    api.mediaDocuments.mockResolvedValue([mediaDocument]);
    api.previewBlob.mockResolvedValue(new Blob(['sample media']));
    api.moveDocument.mockResolvedValue({});
    api.duplicateDocument.mockResolvedValue({});
    api.deleteDocument.mockResolvedValue({});
  });

  it('opens the in-app preview from a media card', async () => {
    renderVideos();

    fireEvent.click(await screen.findByRole('button', { name: 'Preview sample.mp4' }));

    expect(await screen.findByRole('dialog', { name: 'Preview sample.mp4' })).toBeInTheDocument();
  });

  it('loads the actual video content for the grid thumbnail', async () => {
    renderVideos();

    expect(await screen.findByLabelText('Video preview: sample.mp4')).toBeInTheDocument();
    expect(api.previewBlob).toHaveBeenCalledWith('client-file-1', 'document-1');
  });

  it('moves a media document from its row actions', async () => {
    renderVideos();

    fireEvent.click(await screen.findByRole('button', { name: 'Actions for sample.mp4' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Move' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Confirm move' }));

    await waitFor(() => {
      expect(api.moveDocument).toHaveBeenCalledWith('client-file-1', 'document-1', 'folder-1');
    });
  });

  it('copies a media document from its row actions', async () => {
    renderVideos();

    fireEvent.click(await screen.findByRole('button', { name: 'Actions for sample.mp4' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Duplicate' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Confirm copy' }));

    await waitFor(() => {
      expect(api.duplicateDocument).toHaveBeenCalledWith('client-file-1', 'document-1', 'folder-1');
    });
  });

  it('deletes a media document through the recycle-bin confirmation', async () => {
    renderVideos();

    fireEvent.click(await screen.findByRole('button', { name: 'Actions for sample.mp4' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Delete' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Move to recycle bin' }));

    await waitFor(() => {
      expect(api.deleteDocument).toHaveBeenCalledWith('client-file-1', 'document-1');
    });
  });
});
