/**
 * Sprint 6 — Staff · Search + capture-log highlights (F3.2 / F3.4).
 *
 * The page talks to capture-service's staff facade (captureApi.search /
 * captureApi.captureLog) + filesApi.clientFiles for the client filter —
 * all mocked here; preview mode must make zero backend calls.
 */
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SearchPage from './SearchPage';
import { ToastProvider } from '../../components/ui';

const capture = vi.hoisted(() => ({
  search: vi.fn(),
  captureLog: vi.fn(),
}));
const files = vi.hoisted(() => ({
  clientFiles: vi.fn(),
}));

vi.mock('../../lib/api/capture', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/capture')>();
  return { ...actual, captureApi: capture };
});
vi.mock('../../lib/api/files', () => ({
  filesApi: files,
}));
// The page renders row icons through Onboarding's `Art` (an import.meta.glob
// of the figma assets) — stub it out like the connector tests do.
vi.mock('../onboarding/Onboarding', () => ({
  Art: () => <span />,
  Brand: () => <span />,
}));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

function renderPage(props: { preview?: boolean } = {}) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <MemoryRouter initialEntries={['/staff/search']}>
      <QueryClientProvider client={queryClient}>
        <ToastProvider>
          <SearchPage {...props} />
        </ToastProvider>
      </QueryClientProvider>
    </MemoryRouter>
  );
}

const HITS = [
  {
    documentId: 'doc-1',
    clientFileId: 'cf-1',
    clientId: 'client-1',
    clientName: 'Rivermill Trading',
    originalName: 'Trial balance FY25.pdf',
    documentType: 'Trial balance',
    category: 'SOURCE_FINANCIAL_RECORDS',
    source: 'client_file_upload',
    uploadedAt: '2026-06-12T09:30:00Z',
    sizeBytes: 482113,
  },
  {
    documentId: 'doc-2',
    clientFileId: 'cf-2',
    clientId: 'client-2',
    clientName: 'Crestfield Ltd',
    originalName: 'Payroll summary May.xlsx',
    documentType: 'Payroll summary',
    category: 'WORKING_PAPERS',
    source: 'connector_import',
    uploadedAt: '2026-06-11T14:05:00Z',
    sizeBytes: 91240,
  },
];

const CAPTURES = [
  { documentId: 'doc-1', originalName: 'Trial balance FY25.pdf', source: 'client_file_upload', uploadedBy: 'Oliver Bennett', capturedAt: '2026-06-12T09:30:00Z', status: 'CAPTURED' },
  { documentId: 'doc-2', originalName: 'Payroll summary May.xlsx', source: 'connector_import', uploadedBy: null, capturedAt: '2026-06-11T14:05:00Z', status: 'FAILED' },
];

describe('Sprint 6 — staff document search + capture log (F3)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    capture.search.mockResolvedValue(HITS);
    capture.captureLog.mockResolvedValue(CAPTURES);
    files.clientFiles.mockResolvedValue([
      { id: 'cf-1', clientId: 'client-1', name: 'Rivermill Trading — FY25', matterRef: 'FY25' },
      { id: 'cf-2', clientId: 'client-2', name: 'Crestfield Ltd — Payroll', matterRef: 'PAYROLL' },
    ]);
  });

  it('renders the search results + the capture-log card from the mocked backend', async () => {
    renderPage();
    // Live frame: no search has run yet, and the capture-log card loads on
    // mount from the (mocked) backend — wait for its first entry.
    expect(screen.getByText('No search run yet')).toBeInTheDocument();
    await screen.findByText('Payroll summary May.xlsx');
    expect(within(screen.getByTestId('capture-log-card')).getByText('FAILED')).toBeInTheDocument();

    // Run the search.
    fireEvent.click(screen.getByRole('button', { name: 'Search' }));
    await waitFor(() => {
      expect(capture.search).toHaveBeenCalledWith({ limit: 50 });
    });
    // Result rows link into the F2 client-file drill-down.
    const link = await screen.findByRole('link', { name: /Trial balance FY25/ });
    expect(link).toHaveAttribute('href', '/files/cf-1?document=doc-1');
    expect(capture.captureLog).toHaveBeenCalledWith(5);
  });

  it('submits the client ID and resets the filters and results', async () => {
    renderPage();
    await screen.findByRole('option', { name: /Rivermill/ });
    const client = screen.getAllByRole('combobox')[0];
    fireEvent.change(client, { target: { value: 'client-1' } });
    fireEvent.submit(screen.getByRole('button', { name: 'Search' }).closest('form')!);
    await screen.findByRole('link', { name: /Trial balance/ });
    expect(capture.search).toHaveBeenCalledWith({ clientId: 'client-1', limit: 50 });
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    expect(client).toHaveValue('');
    expect(screen.getByText('No search run yet')).toBeInTheDocument();
  });

  it('shows the empty-results state when the backend finds nothing', async () => {
    capture.search.mockResolvedValue([]);
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: 'Search' }));
    expect(await screen.findByTestId('empty-results')).toBeInTheDocument();
    expect(screen.getByText('No documents match')).toBeInTheDocument();
  });

  it('renders a plain access notice on a 403 UNAUTHORIZED_REVIEWER', async () => {
    capture.search.mockRejectedValue(new Error('UNAUTHORIZED_REVIEWER'));
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: 'Search' }));
    expect(await screen.findByTestId('denied-access')).toBeInTheDocument();
    expect(screen.getByText('No client-file access')).toBeInTheDocument();
    expect(screen.getByText(/You need client-file access to search documents/)).toBeInTheDocument();
  });

  it('renders the preview frame from samples with zero backend calls', async () => {
    renderPage({ preview: true });
    // Sample rows in the results card + the capture-log highlights card.
    expect(await screen.findByText('Sample results')).toBeInTheDocument();
    const results = within(screen.getByTestId('search-results'));
    expect(results.getByText('Payroll summary May.xlsx')).toBeInTheDocument();
    expect(screen.getByTestId('capture-log-card')).toBeInTheDocument();
    // P60 is a capture-log-only sample — it proves the highlights card rendered.
    expect(within(screen.getByTestId('capture-log-card')).getByText('P60 2025.pdf')).toBeInTheDocument();
    // Preview rows are inert text, never /files links.
    expect(screen.queryByRole('link', { name: /Trial balance FY25/ })).toBeNull();
    expect(screen.getByText('Preview — search and capture log use sample data; no backend is called.')).toBeInTheDocument();
    // The frame is zero-backend: no search, no capture log, no client files.
    expect(capture.search).not.toHaveBeenCalled();
    expect(capture.captureLog).not.toHaveBeenCalled();
    expect(files.clientFiles).not.toHaveBeenCalled();
    // The Search button stays inert: samples only, a plain toast.
    fireEvent.click(screen.getByRole('button', { name: 'Search' }));
    await waitFor(() => {
      expect(screen.getByText('Preview only')).toBeInTheDocument();
    });
    expect(capture.search).not.toHaveBeenCalled();
  });
});
