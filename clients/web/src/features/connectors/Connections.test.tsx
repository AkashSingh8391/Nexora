import JSZip from 'jszip';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ConnectionsPage from './Connections';
import { ToastProvider } from '../../components/ui';

const connector = vi.hoisted(() => ({
  supported: vi.fn(),
  status: vi.fn(),
  authorize: vi.fn(),
  finishAuthorization: vi.fn(),
  connect: vi.fn(),
  disconnect: vi.fn(),
  probe: vi.fn(),
  provisionClients: vi.fn(),
  pollEvents: vi.fn(),
  sources: vi.fn(),
  backfill: vi.fn(),
  importZip: vi.fn(),
  resume: vi.fn(),
  report: vi.fn(),
}));
const files = vi.hoisted(() => ({
  clientFiles: vi.fn(),
}));

vi.mock('../../lib/api/connector', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/connector')>();
  return { ...actual, connectorApi: connector };
});
vi.mock('../../lib/api/files', () => ({
  filesApi: files,
}));
vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { hasPermission: () => boolean }) => unknown) =>
    selector({ hasPermission: () => true }),
}));
// The page renders provider logos through Onboarding's `Art` (an
// import.meta.glob of the figma assets) — stub it out.
vi.mock('../onboarding/Onboarding', () => ({
  Art: () => <img alt="" />,
  Brand: () => <span />,
}));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

function renderPage() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <ToastProvider>
        <ConnectionsPage />
      </ToastProvider>
    </QueryClientProvider>
  );
}

/** The /designs/connections frame: sample data, zero backend calls. */
function renderPreviewPage() {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <QueryClientProvider client={queryClient}>
      <ToastProvider>
        <ConnectionsPage preview />
      </ToastProvider>
    </QueryClientProvider>
  );
}

const SUPPORTED = { captureAllowed: true, sourceTypes: ['local_folder', 'xero'], connect: '', note: 'note' };

function connectedXero() {
  return [
    {
      connectionId: 'c1',
      sourceType: 'xero',
      sourceName: null,
      status: 'CONNECTED',
      scope: null,
      lastSyncedAt: '2026-01-01T00:00:00Z',
      lastError: null,
      createdAt: '2026-01-01',
    },
  ];
}

describe('Connections page (Sprint 5)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    connector.supported.mockResolvedValue(SUPPORTED);
    connector.status.mockResolvedValue(connectedXero());
    connector.probe.mockResolvedValue({
      connectionId: 'c1',
      sourceType: 'xero',
      status: 'CONNECTED',
      lastSyncedAt: '2026-01-02T00:00:00Z',
      lastError: null,
    });
    connector.connect.mockResolvedValue({ connectionId: 'c1', sourceType: 'xero', reconnected: false, status: 'CONNECTED' });
    connector.sources.mockResolvedValue([{path:'Invoices',count:3}]);
    connector.backfill.mockResolvedValue({
      importId: 'run-1',
      newDocuments: 2,
      report: {
        importId: 'run-1',
        sourceName: 'xero',
        sourceKind: 'CONNECTOR_BACKFILL',
        status: 'COMPLETED',
        total: 3,
        captured: 2,
        skipped: 1,
        failed: 0,
        pending: 0,
        noPendingItems: true,
        completedAt: '2026-01-01T00:00:00Z',
        lastError: null,
        failedItems: [],
        skippedItems: [{ item: 'files:existing.pdf', reason: 'already captured' }],
      } as never,
    });
    files.clientFiles.mockResolvedValue([{ id: 'cf-1', name: 'Test client file', matterRef: 'DEFAULT' }]);
  });

  it('lists the registry’s source types with their live status', async () => {
    renderPage();

    expect(await screen.findByText('Xero')).toBeInTheDocument();
    expect(screen.getByText('Local folder')).toBeInTheDocument();
    // The connected Xero row shows its last sync, the not-yet-connected
    // local folder row offers its Connect action.
    expect(screen.getByText(/Last synced/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Connect Local folder' })).toBeInTheDocument();
  });

  it('surfaces a broken connection prominently with a reconnect path (§6.5)', async () => {
    connector.status.mockResolvedValue([
      {
        connectionId: 'c1',
        sourceType: 'xero',
        sourceName: 'Main org',
        status: 'ERROR',
        scope: null,
        lastSyncedAt: null,
        lastError: 'Token expired — reconnect required',
        createdAt: '2026-01-01',
      },
    ]);
    renderPage();

    const banner = await screen.findByText('Xero connection is not working');
    expect(banner).toBeInTheDocument();
    // The probe reason renders in BOTH the page banner and the provider
    // card's error chip (the §6.5 "surfaced prominently" requirement).
    expect(screen.getAllByText('Token expired — reconnect required').length).toBeGreaterThan(0);
    expect(screen.getByTestId('error-xero')).toHaveTextContent('Token expired — reconnect required');
    connector.authorize.mockRejectedValueOnce(new Error('Provider sign-in is not set up yet.'));
    fireEvent.click(screen.getByRole('button', { name: 'Reconnect ›' }));
    await screen.findByText(/Xero sign-in is not set up/);
    expect(connector.authorize).toHaveBeenCalledWith('xero');
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('completes a matching provider callback and removes the code from the address bar',async()=>{
    sessionStorage.setItem('nexora.connector.signin','sample-state');
    window.history.replaceState({},'', '/connections?state=sample-state&code=test-code');
    connector.finishAuthorization.mockResolvedValueOnce({status:'CONNECTED'});
    renderPage();
    await screen.findByText(/Sign-in complete/);
    expect(connector.finishAuthorization).toHaveBeenCalledWith('test-code','sample-state');
    expect(window.location.search).toBe('');
    expect(sessionStorage.getItem('nexora.connector.signin')).toBeNull();
  });

  it('explains when Drive API is disabled',async()=>{
    sessionStorage.setItem('nexora.connector.signin','sample-state');
    window.history.replaceState({},'', '/connections?state=sample-state&code=test-code');
    connector.finishAuthorization.mockRejectedValueOnce(new Error('DRIVE_API_DISABLED'));
    renderPage();
    await screen.findByText(/Enable the Google Drive API/);
  });

  it('returns from declined consent without connecting',async()=>{
    sessionStorage.setItem('nexora.connector.signin','sample-state');
    window.history.replaceState({},'', '/connections?state=sample-state&error=access_denied');
    renderPage();
    await screen.findByText(/Sign-in cancelled/);
    expect(connector.finishAuthorization).not.toHaveBeenCalled();
  });

  it('connects a provider through the consent modal', async () => {
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: 'Connect Local folder' }));

    // The §5.2 plain-language read-only consent is shown at connect time.
    await screen.findByText(/Nexora will read this folder/);
    fireEvent.click(screen.getByRole('button', { name: 'Connect' }));

    await waitFor(() => {
      expect(connector.connect).toHaveBeenCalledWith(
        expect.objectContaining({ sourceType: 'local_folder', credential: null })
      );
    });
  });

  it('keeps capture unavailable for a pending firm', async () => {
    connector.supported.mockResolvedValueOnce({...SUPPORTED,captureAllowed:false});
    renderPage();
    expect(await screen.findByText(/Firm verification required/)).toBeInTheDocument();
    expect(screen.getByRole('button',{name:'Backfill Xero'})).toBeDisabled();
    expect(screen.queryByRole('button',{name:'Review import'})).toBeNull();
  });

  it('backs a source into a client file and shows the reconciliation report (§6.7)', async () => {
    renderPage();
    fireEvent.click(await screen.findByRole('button', { name: 'Backfill Xero' }));

    // The destination picker appears once the (mocked) clientFiles query
    // resolves — wait for the select before driving it.
    const dialog = screen.getByRole('dialog');
    const destSelect = await waitFor(() => {
      const s = dialog.querySelector('select');
      expect(s).not.toBeNull();
      return s as HTMLSelectElement;
    });
    fireEvent.change(destSelect, { target: { value: 'cf-1' } });
    expect(screen.getByRole('button', {name:'Start backfill'})).toBeDisabled();
    const automatic = screen.getByRole('checkbox',{name:/Keep capturing/});
    expect(automatic).not.toBeChecked();
    fireEvent.click(automatic);
    fireEvent.click(await screen.findByRole('checkbox',{name:/Invoices/}));
    fireEvent.click(screen.getByRole('button', { name: 'Start backfill' }));

    await screen.findByTestId('run-report');
    expect(screen.getByText(/Skipped items \(1\)/)).toBeInTheDocument();
    expect(connector.backfill).toHaveBeenCalledWith('xero', 'cf-1', ['Invoices'], true);
  });

  it('drives the F5 ZIP import through the multipart seam (§6.8)', async () => {
    connector.importZip.mockResolvedValue({
      importId: 'run-zip',
      newDocuments: 1,
      report: {
        importId: 'run-zip',
        sourceName: 'drive.zip',
        sourceKind: 'BULK',
        status: 'COMPLETED',
        total: 1,
        captured: 1,
        skipped: 0,
        failed: 0,
        pending: 0,
        noPendingItems: true,
        completedAt: '2026-01-01T00:00:00Z',
        lastError: null,
        failedItems: [],
        skippedItems: [],
      } as never,
    });
    renderPage();
    const importBtn = await screen.findByRole('button', { name: /Review import/ });
    expect(importBtn).toBeDisabled();

    // Pick a destination client file, then a ZIP archive. The picker
    // appears once the (mocked) clientFiles query resolves.
    const zipSelect = await waitFor(
      () => {
        const s = Array.from(document.querySelectorAll('select')).find((sel) =>
          Array.from(sel.options).some((o) => o.value === 'cf-1')
        );
        expect(s).not.toBeUndefined();
        return s as HTMLSelectElement;
      },
      { timeout: 2000 }
    );
    fireEvent.change(zipSelect, { target: { value: 'cf-1' } });
    const zipFile = new File([await new JSZip().file('VAT/report.pdf', 'sample').generateAsync({type:'blob'})], 'drive.zip', { type: 'application/zip' });
    const fileInput = document.querySelector('input[type="file"]')!;
    fireEvent.change(fileInput, { target: { files: [zipFile] } });

    await waitFor(() => expect(importBtn).toBeEnabled());
    expect(screen.getByText('VAT › report.pdf')).toBeInTheDocument();
    fireEvent.click(importBtn);
    expect(connector.importZip).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button',{name:'Start import'}));

    await waitFor(() => {
      expect(connector.importZip).toHaveBeenCalledWith(zipFile, 'cf-1', undefined);
    });
    // The receipt is the designed reconciliation view, not a spinner.
    await screen.findByTestId('run-report');
  });

  it('lets the General inbox lane reach the review modal (§6.8 matching-driven)', async () => {
    connector.importZip.mockResolvedValue({
      importId: 'run-zip-inbox',
      newDocuments: 1,
      report: {
        importId: 'run-zip-inbox',
        sourceName: 'inbox.zip',
        sourceKind: 'BULK',
        status: 'COMPLETED',
        total: 1,
        captured: 1,
        skipped: 0,
        failed: 0,
        pending: 0,
        noPendingItems: true,
        completedAt: '2026-01-01T00:00:00Z',
        lastError: null,
        failedItems: [],
        skippedItems: [],
      } as never,
    });
    renderPage();
    const importBtn = await screen.findByRole('button', { name: /Review import/ });

    // "General inbox" is a real destination — the button must NOT stay
    // disabled just because no client file is selected.
    const destSelect = await waitFor(
      () => {
        const s = Array.from(document.querySelectorAll('select')).find((sel) =>
          Array.from(sel.options).some((o) => o.value === 'INBOX')
        );
        expect(s).not.toBeUndefined();
        return s as HTMLSelectElement;
      },
      { timeout: 2000 }
    );
    fireEvent.change(destSelect, { target: { value: 'INBOX' } });
    const zipFile = new File([await new JSZip().file('Invoice/report.pdf', 'sample').generateAsync({type:'blob'})], 'inbox.zip', { type: 'application/zip' });
    fireEvent.change(document.querySelector('input[type="file"]')!, { target: { files: [zipFile] } });

    await waitFor(() => expect(importBtn).toBeEnabled());
    fireEvent.click(importBtn);
    fireEvent.click(screen.getByRole('button', { name: 'Start import' }));

    await waitFor(() => {
      // No clientFileId → the matching-driven general-inbox lane.
      expect(connector.importZip).toHaveBeenCalledWith(zipFile, null, undefined);
    });
  });

  it('renders the design-preview frame from samples, with zero backend calls', async () => {
    renderPreviewPage();

    // The sample rows: a connected M365, a broken Xero (the §6.5 banner +
    // error chip show by design), and unconnected Drive / Dropbox.
    expect(await screen.findByText('Microsoft 365')).toBeInTheDocument();
    expect(screen.getByText('Xero connection is not working')).toBeInTheDocument();
    expect(screen.getAllByText('Token expired — reconnect required').length).toBeGreaterThan(0);
    expect(screen.getByText('Google Drive')).toBeInTheDocument();
    expect(screen.getByText('Dropbox')).toBeInTheDocument();
    // The preview frame never touches the backend (queries stay disabled,
    // no mutations fired) — the "preview actions apply only to this visit"
    // convention the other design frames follow.
    expect(connector.supported).not.toHaveBeenCalled();
    expect(connector.status).not.toHaveBeenCalled();
    expect(files.clientFiles).not.toHaveBeenCalled();
  });
});
