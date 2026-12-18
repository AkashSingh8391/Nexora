import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import FilesPage from './FilesPage';

const api = vi.hoisted(() => ({
  clientFiles: vi.fn(),
  documents: vi.fn(),
  folders: vi.fn(),
  recycleBin: vi.fn(),
  upload: vi.fn(),
  uploadInbox: vi.fn(),
  inboxDocuments: vi.fn().mockResolvedValue([]),
  moveFolder: vi.fn(),
}));

// Spread the real module so value exports the page imports (DOCUMENT_STATUSES,
// etc.) are present, and override only the method surface we assert on.
vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return { ...actual, filesApi: api };
});
vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { hasPermission: () => boolean }) => unknown) =>
    selector({ hasPermission: () => true }),
}));
vi.mock('../workspace/SelectFilesModal', () => ({
  default: ({
    open,
    context,
    onFilesSelected,
  }: {
    open: boolean;
    context?: string;
    onFilesSelected?: (files: File[]) => void;
  }) =>
    open ? (
      <div>
        <span data-testid="upload-context">{context}</span>
        <button onClick={() => onFilesSelected?.([new File(['sample'], 'sample.txt')])}>
          Confirm selected files
        </button>
      </div>
    ) : null,
}));

// Vitest's globals are disabled here, so testing-library's auto-cleanup is
// not registered — unmount each render explicitly or a later test's
// getByRole('button', …) would find an earlier test's leftover DOM too.
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

/** Mounts the real Smart Drive route tree (/files + the two drill-down
 *  routes) so Link / navigate calls between them are exercised. */
function renderRoute(initialPath: string = '/files') {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false } },
  });
  const router = createMemoryRouter(
    [
      { path: '/files', element: <FilesPage /> },
      { path: '/files/:cfId', element: <FilesPage /> },
      { path: '/files/:cfId/folders/:folderId', element: <FilesPage /> },
    ],
    { initialEntries: [initialPath] },
  );
  return render(
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>
  );
}

describe('FilesPage client-file / folder pages', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    api.clientFiles.mockResolvedValue([
      { id: 'client-file-1', name: 'Test client file', matterRef: 'DEFAULT' },
    ]);
    api.documents.mockResolvedValue([]);
    api.folders.mockResolvedValue([
      { id: 'folder-1', name: 'Folder', parentId: null, path: 'Folder', sortOrder: 0 },
      { id: 'subfolder-1', name: 'Subfolder', parentId: 'folder-1', path: 'Folder/Subfolder', sortOrder: 0 },
    ]);
    api.recycleBin.mockResolvedValue([]);
    api.upload.mockResolvedValue({});
    api.inboxDocuments.mockResolvedValue([]);
    api.uploadInbox.mockResolvedValue({ clientFileId: null });
    api.moveFolder.mockResolvedValue({ id: 'moved', name: 'Moved', parentId: null, path: 'Moved', sortOrder: 0 });
  });

  it('navigates client → folder pages and uploads into the opened folder', async () => {
    renderRoute('/files');

    // Click the client card → lands on the client-file page (131:68).
    fireEvent.click(await screen.findByRole('link', { name: 'Test client file' }));
    await screen.findByText('Documents in root');
    expect(await screen.findByText(/Client file \//)).toHaveTextContent('folder');

    // Open the FIRST folder row ("Folder", folder-1) → folder page (132:112).
    const openButtons = await screen.findAllByRole('button', { name: /Open folder/ });
    fireEvent.click(openButtons[0]);
    expect(screen.getByRole('heading', { name: 'Folder' })).toBeInTheDocument();

    // The folder page's "Upload documents" targets the open folder.
    fireEvent.click(await screen.findByRole('button', { name: 'Upload documents' }));
    expect(screen.getByTestId('upload-context')).toHaveTextContent('Test client file / Folder');

    fireEvent.click(screen.getByRole('button', { name: 'Confirm selected files' }));

    await waitFor(() => {
      expect(api.upload).toHaveBeenCalledWith(
        'client-file-1',
        expect.any(File),
        expect.any(Function),
        'folder-1'
      );
    });
  });

  it('the client-file-level upload action targets the root', async () => {
    renderRoute('/files');

    // Land on the client-file page (root view, no folder open).
    fireEvent.click(await screen.findByRole('link', { name: 'Test client file' }));
    await screen.findByText('Documents in root');

    fireEvent.click(screen.getByRole('button', { name: 'Upload documents' }));
    expect(screen.getByTestId('upload-context')).toHaveTextContent('Test client file');
    fireEvent.click(screen.getByRole('button', { name: 'Confirm selected files' }));

    await waitFor(() => {
      expect(api.upload).toHaveBeenCalledWith(
        'client-file-1',
        expect.any(File),
        expect.any(Function),
        null
      );
    });
  });

  it('keeps both inbox files with a numbered name when the user confirms', async () => {
    api.inboxDocuments.mockResolvedValue([{originalName:'sample.txt', folderId:null, sha256:'different'}]);
    renderRoute('/files');
    fireEvent.click(await screen.findByRole('button', {name:'Upload files'}));
    fireEvent.click(screen.getByRole('button', {name:'Confirm selected files'}));
    const keep = await screen.findByRole('button', {name:'Keep both'});
    expect(api.uploadInbox).not.toHaveBeenCalled();
    fireEvent.click(keep);
    await waitFor(() => expect(api.uploadInbox.mock.calls[0]?.[0].name).toBe('sample (1).txt'));
  });

  it('uploads from Smart Drive landing into the General Inbox Tray instead of the first client file', async () => {
    api.uploadInbox.mockResolvedValue({
      documentId: 'inbox-document-1',
      clientFileId: null,
      originalName: 'sample.txt',
      captureStatus: 'CAPTURED',
    });
    renderRoute('/files');

    fireEvent.click(await screen.findByRole('button', { name: 'Upload files' }));
    expect(screen.getByTestId('upload-context')).toHaveTextContent('General Inbox Tray');
    fireEvent.click(screen.getByRole('button', { name: 'Confirm selected files' }));

    await waitFor(() => {
      expect(api.uploadInbox).toHaveBeenCalledWith(expect.any(File), expect.any(Function));
      expect(api.upload).not.toHaveBeenCalled();
    });
  });

  it('opens the document actions menu above the trigger when it would be cut off below', async () => {
    api.clientFiles.mockResolvedValue([
      { id: 'client-file-1', name: 'Test client file', matterRef: 'DEFAULT' },
    ]);
    api.documents.mockResolvedValue([
      {
        id: 'document-1',
        clientFileId: 'client-file-1',
        folderId: null,
        filename: 'final-document.pdf',
        originalName: 'final-document.pdf',
        mimeType: 'application/pdf',
        sizeBytes: 1024,
        sha256: null,
        version: 1,
        isLatest: true,
        uploadedBy: null,
        uploadedAt: '2026-01-01T00:00:00Z',
        deletedAt: null,
        retentionUntil: null,
        retentionTimezone: null,
      },
    ]);
    api.folders.mockResolvedValue([]);

    Object.defineProperty(window, 'innerHeight', { configurable: true, value: 500 });
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      if (this.classList.contains('fd-sd-kebab-trigger')) {
        return {
          top: 430, bottom: 462, left: 700, right: 732, width: 32, height: 32,
          x: 700, y: 430, toJSON: () => ({}),
        };
      }
      if (this.classList.contains('fd-sd-kebab-menu')) {
        return {
          top: 0, bottom: 360, left: 0, right: 190, width: 190, height: 360,
          x: 0, y: 0, toJSON: () => ({}),
        };
      }
      return {
        top: 0, bottom: 0, left: 0, right: 0, width: 0, height: 0,
        x: 0, y: 0, toJSON: () => ({}),
      };
    });

    renderRoute('/files/client-file-1');
    const trigger = await screen.findByRole('button', { name: 'Actions for final-document.pdf' });
    fireEvent.click(trigger);

    const menu = await screen.findByRole('menu', { name: 'Actions for final-document.pdf' });
    expect(menu).toHaveStyle({ top: '64px' });
  });

  it('deep-links straight to a folder page', async () => {
    renderRoute('/files/client-file-1/folders/folder-1');

    // The folder view renders directly, with its own document list + back link.
    // (The client-files query is still loading on first paint, so the back
    // link briefly shows the generic label until it resolves.)
    await screen.findByRole('heading', { name: 'Folder' });
    expect(await screen.findByText('← Test client file folders')).toBeInTheDocument();
    expect(screen.getByText(/No documents in this folder yet/)).toBeInTheDocument();
  });

  // ── Folder drag-and-drop move ────────────────────────────────────────────
  // jsdom has no native DataTransfer, so a minimal fake carries the
  // 'text/haawks-folder' marker the handlers check on each event.
  function fakeFolderDataTransfer() {
    return {
      types: ['text/haawks-folder'],
      files: [] as unknown as FileList,
      items: [] as unknown as DataTransferItemList,
      setData: () => {},
      getData: () => '',
      setDragImage: () => {},
      dropEffect: '',
      effectAllowed: '',
    } as unknown as DataTransfer;
  }

  it('drag-and-dropping a subfolder to the root stages a confirm move', async () => {
    renderRoute('/files');
    fireEvent.click(await screen.findByRole('link', { name: 'Test client file' }));
    await screen.findByText('Documents in root');

    // Drag "Subfolder" (a child of "Folder") off its row.
    const src = screen.getByTestId('folder-row-Subfolder');
    fireEvent.dragStart(src, { dataTransfer: fakeFolderDataTransfer() });
    expect(src.className).toContain('is-dragging');
    // The root drop zone only appears mid-drag.
    const rootDrop = screen.getByText('Drop here to move to root').closest('[class*="rootdrop"]')!;

    // Hover the root zone → it highlights, then drop → confirm dialog.
    fireEvent.dragOver(rootDrop, { dataTransfer: fakeFolderDataTransfer() });
    expect(rootDrop.className).toContain('is-active');
    fireEvent.drop(rootDrop, { dataTransfer: fakeFolderDataTransfer() });

    const confirmBtn = await screen.findByRole('button', { name: 'Move folder' });
    expect(await screen.findByText('Move folder?')).toBeInTheDocument();
    fireEvent.click(confirmBtn);
    await waitFor(() => {
      expect(api.moveFolder).toHaveBeenCalledWith('client-file-1', 'subfolder-1', null);
    });
  });

  it('drag-and-dropping a folder onto another permitted folder stages a confirm move', async () => {
    renderRoute('/files');
    fireEvent.click(await screen.findByRole('link', { name: 'Test client file' }));
    await screen.findByText('Documents in root');

    // Drag "Subfolder" over the "Folder" row (a valid, permitted target).
    const src = screen.getByTestId('folder-row-Subfolder');
    fireEvent.dragStart(src, { dataTransfer: fakeFolderDataTransfer() });

    const dest = screen.getByTestId('folder-row-Folder');
    fireEvent.dragOver(dest, { dataTransfer: fakeFolderDataTransfer() });
    // Valid destination → purple ring class, not the maroon invalid one.
    expect(dest.className).toContain('is-drop-target');
    expect(dest.className).not.toContain('is-drop-invalid');

    fireEvent.drop(dest, { dataTransfer: fakeFolderDataTransfer() });
    const confirmBtn = await screen.findByRole('button', { name: 'Move folder' });
    // The subject line is "Subfolder → Folder" split across elements (the
    // arrow is its own <span>), so match the whole subject node by text.
    expect(
      screen.getByText((_content, el) => {
        if (!el || el.className !== 'fd-dialog-move-subject') return false;
        return el.textContent === 'Subfolder → Folder';
      })
    ).toBeInTheDocument();
    fireEvent.click(confirmBtn);
    await waitFor(() => {
      expect(api.moveFolder).toHaveBeenCalledWith('client-file-1', 'subfolder-1', 'folder-1');
    });
  });

  it('a folder dragged onto its own descendant is rejected, root drop still works', async () => {
    renderRoute('/files');
    fireEvent.click(await screen.findByRole('link', { name: 'Test client file' }));
    await screen.findByText('Documents in root');

    // Drag "Folder" — "Subfolder" is its descendant, so it must be INVALID.
    const src = screen.getByTestId('folder-row-Folder');
    fireEvent.dragStart(src, { dataTransfer: fakeFolderDataTransfer() });

    const dest = screen.getByTestId('folder-row-Subfolder');
    fireEvent.dragOver(dest, { dataTransfer: fakeFolderDataTransfer() });
    expect(dest.className).toContain('is-drop-invalid');
    fireEvent.drop(dest, { dataTransfer: fakeFolderDataTransfer() });

    // A prohibited drop is a no-op: no confirm dialog, no API call.
    expect(screen.queryByRole('button', { name: 'Move folder' })).not.toBeInTheDocument();
    expect(api.moveFolder).not.toHaveBeenCalled();

    // The root drop zone remains a valid target for the same drag.
    const rootDrop = screen.getByText('Drop here to move to root').closest('[class*="rootdrop"]')!;
    fireEvent.dragOver(rootDrop, { dataTransfer: fakeFolderDataTransfer() });
    fireEvent.drop(rootDrop, { dataTransfer: fakeFolderDataTransfer() });
    const confirmBtn = await screen.findByRole('button', { name: 'Move folder' });
    fireEvent.click(confirmBtn);
    await waitFor(() => {
      expect(api.moveFolder).toHaveBeenCalledWith('client-file-1', 'folder-1', null);
    });
  });
});

describe('FilesPage document capture status (Sprint 4)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    api.clientFiles.mockResolvedValue([
      { id: 'client-file-1', name: 'Test client file', matterRef: 'DEFAULT' },
    ]);
    api.documents.mockResolvedValue([]);
    api.folders.mockResolvedValue([]);
    api.recycleBin.mockResolvedValue([]);
    api.upload.mockResolvedValue({});
    api.inboxDocuments.mockResolvedValue([]);
    api.uploadInbox.mockResolvedValue({ clientFileId: null });
    api.moveFolder.mockResolvedValue({ id: 'moved', name: 'Moved', parentId: null, path: 'Moved', sortOrder: 0 });
  });

  /** A minimal listing document (the listing API never carries captureStatus). */
  function listingDoc(id: string, name: string) {
    return {
      id,
      clientFileId: 'client-file-1',
      folderId: null,
      filename: name,
      originalName: name,
      mimeType: 'text/plain',
      sizeBytes: 8,
      sha256: null,
      version: 1,
      isLatest: true,
      uploadedBy: null,
      uploadedAt: '2026-01-01T00:00:00Z',
      deletedAt: null,
      retentionUntil: null,
      retentionTimezone: null,
    };
  }

  it('shows a capture-status badge for a document uploaded this session, and none when the backend sent no status', async () => {
    // After the upload succeeds, the listing refetch shows both documents:
    // document-1 was uploaded this session (its response carried captureStatus);
    // document-2 predates the session (no captureStatus observed → no badge).
    api.documents.mockResolvedValue([
      listingDoc('document-1', 'captured-doc.txt'),
      listingDoc('document-2', 'plain-doc.txt'),
    ]);
    // The Sprint 4 upload response carries captureStatus.
    api.upload.mockResolvedValueOnce({
      documentId: 'document-1',
      clientFileId: 'client-file-1',
      originalName: 'captured-doc.txt',
      captureStatus: 'CAPTURED',
    });

    renderRoute('/files/client-file-1');
    await screen.findByText('Documents in root');

    // Upload via the modal mock → the mutation records document-1's status.
    fireEvent.click(screen.getByRole('button', { name: 'Upload documents' }));
    fireEvent.click(screen.getByRole('button', { name: 'Confirm selected files' }));

    // CAPTURED → the success-toned "Captured" badge appears on document-1's
    // drill-down row (documents in this view render as .fd-sd-drillrow).
    await waitFor(() => {
      const row = screen.getByText('captured-doc.txt').closest('.fd-sd-drillrow')!;
      expect(row.querySelector('.bg-green-100')?.textContent).toBe('Captured');
    });

    // document-2 was never uploaded this session → the UI must not invent a
    // status for it: no capture badge of any tone on its row.
    const plainRow = screen.getByText('plain-doc.txt').closest('.fd-sd-drillrow')!;
    expect(plainRow.textContent).not.toContain('Captured');
    expect(plainRow.textContent).not.toContain('Pending capture');
    expect(plainRow.textContent).not.toContain('Capture failed');
  });
});
