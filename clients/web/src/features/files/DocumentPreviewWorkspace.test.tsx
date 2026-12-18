// Sprint 3 FR-05 — document preview workspace.
//
// Covers: the Preview entry point, PDF / image / DOCX / XLSX / unsupported
// viewers, loading + error states, download action, and the four info-panel
// tabs (Details / Versions / Activity / Security — including the no-fake-data
// security state).
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, waitFor, cleanup } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import DocumentPreviewWorkspace from './DocumentPreviewWorkspace';
import * as filesApiModule from '../../lib/api/files';
import { useAuthStore } from '../auth/store';

// ── mocks ───────────────────────────────────────────────────────────────────

vi.mock('../../lib/api/files', () => ({
  filesApi: {
    previewMeta: vi.fn(),
    previewBlob: vi.fn(),
    previewDocx: vi.fn(),
    previewXlsx: vi.fn(),
    documentActivity: vi.fn(),
    versions: vi.fn(),
    restoreVersion: vi.fn(),
    download: vi.fn(),
  },
}));

const filesApi = filesApiModule.filesApi;

// Permission grant: the component reads permissions through the real
// selector hook (useAuthStore((s) => s.hasPermission)), which consults the
// live store state — not a getState() mock. The store's hasPermission()
// honors the '*' wildcard, so setting permissions: ['*'] grants every check.
function grantPermissions() {
  useAuthStore.setState({ permissions: ['*'], status: 'idle', error: null });
}

// ── helpers ─────────────────────────────────────────────────────────────────

function baseDoc(overrides: Record<string, unknown> = {}) {
  return {
    id: 'doc-1',
    clientFileId: 'cf-1',
    folderId: null,
    filename: 'report.pdf',
    originalName: 'report.pdf',
    mimeType: 'application/pdf',
    sizeBytes: 2048,
    sha256: 'abc',
    version: 1,
    isLatest: true,
    uploadedBy: null,
    uploadedAt: '2026-01-01T00:00:00Z',
    deletedAt: null,
    retentionUntil: null,
    retentionTimezone: null,
    ...overrides,
  };
}

function renderWorkspace(docOverrides: Record<string, unknown> = {}) {
  const qc = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <QueryClientProvider client={qc}>
      <DocumentPreviewWorkspace
        cfId="cf-1"
        doc={baseDoc(docOverrides)}
        clientName="Acme Ltd"
        folderPath={null}
        onClose={() => {}}
      />
    </QueryClientProvider>
  );
}

function meta(previewType: filesApiModule.DocumentPreviewMeta["previewType"], extra: Record<string, unknown> = {}) {
  return {
    id: 'doc-1',
    originalName: 'report.pdf',
    mimeType: 'application/pdf',
    sizeBytes: 2048,
    sha256: 'abc',
    version: 1,
    previewType,
    retentionUntil: null,
    retentionClass: null,
    retentionTimezone: null,
    ...extra,
  };
}

beforeEach(() => {
  vi.resetAllMocks();
  grantPermissions();
  (filesApi.documentActivity as ReturnType<typeof vi.fn>).mockResolvedValue([]);
  (filesApi.versions as ReturnType<typeof vi.fn>).mockResolvedValue([]);
});

afterEach(() => {
  cleanup();
  // Reset the auth store so a test's permissions can't leak into the next one.
  useAuthStore.setState({ permissions: [] });
});

// jsdom has no object-URL implementation — the PDF/image viewers build an
// <iframe>/<img> from a blob URL. Provide a minimal stand-in.
vi.stubGlobal('URL', Object.assign(class extends URL {}, {
  createObjectURL: (blob: Blob) => `blob:mock-${blob.size}`,
  revokeObjectURL: () => {},
}));

// ── header + entry points ───────────────────────────────────────────────────

describe('header', () => {
  it('shows the name, size, client and Close/Download controls', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    renderWorkspace();
    // The name shows in the header and again in the Details tab — assert it renders.
    await waitFor(() => expect(screen.getAllByText('report.pdf').length).toBeGreaterThan(0));
    // "2.0 KB" / "Acme Ltd" appear in both the header and the Details tab.
    expect(screen.getAllByText('2.0 KB').length).toBeGreaterThan(0);
    expect(screen.getAllByText('Acme Ltd').length).toBeGreaterThan(0);
    expect(screen.getByRole('button', { name: /close/i })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /download/i })).toBeInTheDocument();
  });
});

// ── viewers ─────────────────────────────────────────────────────────────────

describe('viewers', () => {
  it('PDF: renders a native iframe from the preview blob URL', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    (filesApi.previewBlob as ReturnType<typeof vi.fn>).mockResolvedValue(new Blob(['%PDF-1.4'], { type: 'application/pdf' }));
    const { container } = renderWorkspace();
    await waitFor(() => {
      const frame = container.querySelector('iframe');
      expect(frame).not.toBeNull();
      expect(frame?.getAttribute('src')).toMatch(/^blob:/);
    });
    // No version param → the latest version's stream.
    expect((filesApi.previewBlob as ReturnType<typeof vi.fn>).mock.calls[0]?.[2]).toBeUndefined();
  });

  it('image: renders an <img> and zoom controls work', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('image'));
    (filesApi.previewBlob as ReturnType<typeof vi.fn>).mockResolvedValue(new Blob(['png'], { type: 'image/png' }));
    renderWorkspace({ mimeType: 'image/png', originalName: 'a.png' });
    await screen.findByRole('img');
    const user = userEvent.setup();
    await user.click(screen.getByRole('button', { name: '+', hidden: true }));
    expect(screen.getByText('125%')).toBeInTheDocument();
  });

  it.each(['docx','pptx'] as const)('isolates formatted %s previews', async kind => {
    vi.mocked(filesApi.previewMeta).mockResolvedValue(meta(kind));
    vi.mocked(filesApi.previewBlob).mockResolvedValue(new Blob(['office']));
    renderWorkspace({ originalName: 'example.' + kind });
    const frame = await screen.findByTitle('example.' + kind);
    expect(frame).toHaveAttribute('sandbox', 'allow-scripts');
    expect(frame.getAttribute('srcdoc')).toContain(kind === 'docx' ? 'docx.renderAsync' : 'pptxPreview.init');
  });

  it('XLSX: renders per-sheet tabs and cell values', async () => {
    vi.mocked(filesApi.previewMeta).mockResolvedValue(meta('xlsx'));
    const XLSX = await import('xlsx');
    const book = XLSX.utils.book_new();
    XLSX.utils.book_append_sheet(book, XLSX.utils.aoa_to_sheet([['a',1],[null,2]]), 'Sheet1');
    XLSX.utils.book_append_sheet(book, XLSX.utils.aoa_to_sheet([['x']]), 'Sheet2');
    const buffer = XLSX.write(book, {type:'array', bookType:'xlsx'});
    vi.mocked(filesApi.previewBlob).mockResolvedValue(new Blob([buffer]));
    renderWorkspace({ mimeType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', originalName: 'a.xlsx' });
    await waitFor(() => screen.getByText('1'));
    // switch to the second worksheet tab
    await userEvent.setup().click(screen.getByRole('button', { name: 'Sheet2' }));
    await screen.findByText('x');
  });

  it('unsupported format: clear message + Download (never silent, never corrupt)', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('unsupported'));
    renderWorkspace({ mimeType: 'application/x-archive', originalName: 'a.bin' });
    await screen.findByText(/No in-app preview is available/);
    expect(screen.getByRole('button', { name: /download instead/i })).toBeInTheDocument();
  });
});

// ── loading / error states ──────────────────────────────────────────────────

describe('states', () => {
  it('shows a loading state while metadata resolves', () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockReturnValue(new Promise(() => {}));
    renderWorkspace();
    expect(screen.getByText('Loading preview…')).toBeInTheDocument();
  });

  it('surfaces a storage error with a retry action', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockRejectedValue(
      new Error('storage unavailable')
    );
    renderWorkspace();
    await screen.findByText(/storage unavailable/);
    expect(screen.getByRole('button', { name: /retry/i })).toBeInTheDocument();
  });
});

// ── info panel tabs ─────────────────────────────────────────────────────────

describe('info panel tabs', () => {
  it('DETAILS: shows the real metadata (no invented fields)', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    renderWorkspace();
    await waitFor(() => screen.getByText('SHA-256'));
    expect(screen.getByText('abc…')).toBeInTheDocument();
  });

  it('VERSIONS: lists versions with view/download/restore', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    (filesApi.versions as ReturnType<typeof vi.fn>).mockResolvedValue([
      { version: 2, filename: 'f', sizeBytes: 5, sha256: null, uploadedBy: null, uploadedAt: '2026-02-01T00:00:00Z', changeNote: 'edited' },
      { version: 1, filename: 'f', sizeBytes: 5, sha256: null, uploadedBy: null, uploadedAt: '2026-01-01T00:00:00Z', changeNote: null },
    ]);
    renderWorkspace({ version: 2 });
    const user = userEvent.setup();
    await user.click(screen.getByRole('tab', { name: 'Versions' }));
    await waitFor(() => screen.getByText('edited'));
    expect(screen.getByRole('button', { name: 'View' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Restore' })).toBeInTheDocument();
  });

  it('ACTIVITY: shows the audit feed with actor + timestamp', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    (filesApi.documentActivity as ReturnType<typeof vi.fn>).mockResolvedValue([
      { action: 'document.uploaded', actorName: 'Ada Lovelace', occurredAt: '2026-01-01T00:00:00Z', details: {} },
      { action: 'document.renamed', actorName: null, occurredAt: '2026-01-02T00:00:00Z', details: {} },
    ]);
    renderWorkspace();
    const user = userEvent.setup();
    await user.click(screen.getByRole('tab', { name: 'Activity' }));
    await screen.findByText('Uploaded');
    expect(screen.getByText('by Ada Lovelace')).toBeInTheDocument();
    expect(screen.getByText('Renamed')).toBeInTheDocument();
  });

  it('SECURITY: shows real retention data and labels seal as not-implemented (no dummy status)', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(
      meta('pdf', { retentionClass: 'RETENTION_7YR', retentionUntil: '2033-01-01T00:00:00Z' })
    );
    renderWorkspace();
    const user = userEvent.setup();
    await user.click(screen.getByRole('tab', { name: 'Security' }));
    await screen.findByText(/Not implemented/i);
    expect(screen.getByText('RETENTION_7YR')).toBeInTheDocument();
  });
});

// ── version viewing ─────────────────────────────────────────────────────────

describe('version viewing', () => {
  it("Viewing a historical version requests that version's bytes (originals untouched)", async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    (filesApi.versions as ReturnType<typeof vi.fn>).mockResolvedValue([
      { version: 2, filename: 'f', sizeBytes: 5, sha256: null, uploadedBy: null, uploadedAt: '2026-02-01T00:00:00Z', changeNote: null },
      { version: 1, filename: 'f', sizeBytes: 5, sha256: null, uploadedBy: null, uploadedAt: '2026-01-01T00:00:00Z', changeNote: null },
    ]);
    (filesApi.previewBlob as ReturnType<typeof vi.fn>).mockResolvedValue(new Blob(['pdf']));
    renderWorkspace({ version: 2 });
    const user = userEvent.setup();
    await user.click(screen.getByRole('tab', { name: 'Versions' }));
    await user.click(screen.getByRole('button', { name: 'View' }));
    // The viewer must now fetch the historical version's stream, not the latest.
    await waitFor(() => {
      const calls = (filesApi.previewBlob as ReturnType<typeof vi.fn>).mock.calls;
      expect(calls[calls.length - 1]?.[2]).toBe(1);
    });
  });

  it('Restore goes through the existing restore workflow', async () => {
    (filesApi.previewMeta as ReturnType<typeof vi.fn>).mockResolvedValue(meta('pdf'));
    (filesApi.versions as ReturnType<typeof vi.fn>).mockResolvedValue([
      { version: 2, filename: 'f', sizeBytes: 5, sha256: null, uploadedBy: null, uploadedAt: '2026-02-01T00:00:00Z', changeNote: null },
      { version: 1, filename: 'f', sizeBytes: 5, sha256: null, uploadedBy: null, uploadedAt: '2026-01-01T00:00:00Z', changeNote: null },
    ]);
    (filesApi.restoreVersion as ReturnType<typeof vi.fn>).mockResolvedValue(baseDoc());
    renderWorkspace({ version: 2 });
    const user = userEvent.setup();
    await user.click(screen.getByRole('tab', { name: 'Versions' }));
    await user.click(screen.getByRole('button', { name: 'Restore' }));
    await waitFor(() =>
      expect((filesApi.restoreVersion as ReturnType<typeof vi.fn>).mock.calls[0]?.[2]).toBe(1)
    );
  });
});
