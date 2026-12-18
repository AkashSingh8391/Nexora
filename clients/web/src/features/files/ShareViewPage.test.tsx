/**
 * ShareViewPage — password-gate regression (the "Invalid share link password"
 * bug: the page stored only the error MESSAGE, so `apiStatusOf(error)` was
 * always 0 and the 403 password gate never rendered — the raw backend 403
 * text showed instead. The status must come from the thrown error, not the
 * re-derived string.)
 */

import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import ShareViewPage from './ShareViewPage';
import { filesApi } from '../../lib/api/files';

/** A minimal AxiosError shape — `apiStatusOf` keys off `axios.isAxiosError`,
 *  which requires the `isAxiosError` flag. */
function axiosLike(status: number, message: string): unknown {
  const e = new Error(message) as Error & { isAxiosError: boolean; config: unknown; code: string; response: { status: number; data: Record<string, string> } };
  e.isAxiosError = true;
  e.config = {};
  e.code = `ERR_HTTP_${status}`;
  e.response = { status, data: { error: status === 404 ? 'NOT_FOUND' : 'FORBIDDEN', message } };
  return e;
}



vi.mock('../../lib/api/files', () => ({
  filesApi: {
    publicShareInfo: vi.fn(),
    publicShareDownload: vi.fn(),
    deletionCertificate: vi.fn(),
  },
}));

// Office-format parsers (OfficePreview's dynamic imports) — the preview
// tests feed fake bytes through; only the preview describe blocks ever
// trigger these imports, so the password-gate tests above stay unaffected.
vi.mock('mammoth', () => ({ default: { convertToHtml: async () => ({ value: '<h1>doc</h1>' }) } }));
vi.mock('xlsx', () => ({ read: () => ({ SheetNames: ['S1'] }), utils: { sheet_to_json: () => [[1, 2]] } }));
vi.mock('jszip', () => ({ default: { loadAsync: async () => ({ files: {} }) } }));

function renderShare(token: string) {
  const router = createMemoryRouter(
    [
      { path: '/share/:token', element: <ShareViewPage /> },
      { path: '/', element: <div>home</div> },
    ],
    { initialEntries: [`/share/${token}`] },
  );
  return render(<RouterProvider router={router} />);
}

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('ShareViewPage password gate', () => {
  it('shows the password gate on a 403 (unknown link → asks for a password), not the raw backend message', async () => {
    vi.mocked(filesApi.publicShareInfo).mockRejectedValue(
      axiosLike(403, 'Invalid share link password'),
    );

    renderShare('token-pw');

    // The gate renders: the page no longer leaks "Invalid share link password".
    await waitFor(() => {
      expect(screen.getByText('This shared document is password-protected.')).toBeTruthy();
    });
    expect(screen.queryByText('Invalid share link password')).toBeNull();
    expect(screen.getByRole('button', { name: 'Unlock' })).toBeTruthy();
  });

  it('keeps the password gate open on a wrong password (another 403)', async () => {
    vi.mocked(filesApi.publicShareInfo).mockRejectedValue(
      axiosLike(403, 'Invalid share link password'),
    );

    renderShare('token-pw');
    await waitFor(() => expect(screen.getByText('This shared document is password-protected.')).toBeTruthy());

    // Typing must NOT hit the network — the backend 403s every wrong/absent
    // password, so per-keystroke requests would flood the console. Only the
    // explicit Unlock click submits the typed value.
    const callsBefore = vi.mocked(filesApi.publicShareInfo).mock.calls.length;
    fireEvent.change(screen.getByPlaceholderText('Password'), { target: { value: 'nope' } });
    expect(vi.mocked(filesApi.publicShareInfo).mock.calls.length).toBe(callsBefore);

    // Unlock submits 'nope' → backend 403s again → the gate tightens to
    // "Incorrect password." (safe: the visitor is already trying).
    fireEvent.click(screen.getByRole('button', { name: 'Unlock' }));
    await waitFor(() =>
      expect(filesApi.publicShareInfo).toHaveBeenCalledWith('token-pw', 'nope'),
    );
    await waitFor(() => expect(screen.getByText('Incorrect password.')).toBeTruthy());
    expect(screen.queryByText('Invalid share link password')).toBeNull();
  });

  it('grants access once the correct password is submitted', async () => {
    const info = {
      documentId: 'doc-1',
      originalName: 'report.pdf',
      mimeType: 'application/pdf',
      sizeBytes: 2048,
      sha256: 'abc',
      version: 1,
      watermarkEnabled: false,
      scope: 'DOCUMENT',
      documents: [],
    };
    // 1st resolve (no password) → 403; after Unlock the correct password →
    // the metadata.
    vi.mocked(filesApi.publicShareInfo)
      .mockRejectedValueOnce(axiosLike(403, 'Invalid share link password'))
      .mockResolvedValue(info as never);

    renderShare('token-pw');
    await waitFor(() => expect(screen.getByText('This shared document is password-protected.')).toBeTruthy());

    // Type + Unlock (the only network trigger).
    fireEvent.change(screen.getByPlaceholderText('Password'), { target: { value: 's3cret' } });
    fireEvent.click(screen.getByRole('button', { name: 'Unlock' }));

    await waitFor(() => expect(screen.getByText('report.pdf')).toBeTruthy());
    expect(filesApi.publicShareInfo).toHaveBeenLastCalledWith('token-pw', 's3cret');
    expect(screen.getByRole('button', { name: 'Download' })).toBeTruthy();
  });

  it('shows the unavailable message on a 404 (unknown / expired / revoked)', async () => {
    vi.mocked(filesApi.publicShareInfo).mockRejectedValue(axiosLike(404, 'Share link not found or no longer available'));

    renderShare('token-gone');

    await waitFor(() =>
      expect(screen.getByText(/This shared link is not available/i)).toBeTruthy(),
    );
    expect(screen.queryByText('This shared document is password-protected.')).toBeNull();
  });
});

/** Stub out the in-page preview fetch (global fetch → the public share
 *  bytes endpoint) and dynamic office-format parsers so tests stay fast
 *  and jsdom-safe. */
function stubPreviewFetch(ok = true) {
  const blob = new Blob(['x'], { type: 'application/octet-stream' });
  vi.stubGlobal('fetch', vi.fn(async () => ({
    ok,
    status: ok ? 200 : 403,
    blob: async () => blob,
  })));
}

describe('ShareViewPage preview + download permission', () => {
  const LINK = (over: Record<string, unknown> = {}) => ({
    documentId: 'doc-1',
    originalName: 'report.docx',
    mimeType: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    sizeBytes: 2048,
    sha256: 'abc',
    version: 1,
    watermarkEnabled: false,
    scope: 'DOCUMENT',
    documents: [],
    ...over,
  });

  it('offers a Preview button and, for a DOWNLOAD link, also Download', async () => {
    stubPreviewFetch();
    vi.mocked(filesApi.publicShareInfo).mockResolvedValue(LINK({ accessKind: 'DOWNLOAD' }) as never);

    renderShare('token-dl');

    expect(await screen.findByRole('button', { name: 'Preview' })).toBeTruthy();
    expect(screen.getByRole('button', { name: 'Download' })).toBeTruthy();
    // No "view only" badge on a download-capable link.
    expect(screen.queryByText('view only')).toBeNull();
  });

  it('hides the Download affordance on a VIEW-only link (backend enforces the same)', async () => {
    stubPreviewFetch();
    vi.mocked(filesApi.publicShareInfo).mockResolvedValue(LINK({ accessKind: 'VIEW' }) as never);

    renderShare('token-view');

    // Preview stays available; Download is removed entirely (not just disabled),
    // and the view-only note explains why.
    expect(await screen.findByRole('button', { name: 'Preview' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Download' })).toBeNull();
    expect(await screen.findByText(/View-only link — preview is available, downloading is disabled/)).toBeTruthy();
  });

  it('opens the in-page preview (office + media) without a download', async () => {
    stubPreviewFetch();
    vi.mocked(filesApi.publicShareInfo).mockResolvedValue(LINK({ accessKind: 'VIEW' }) as never);

    renderShare('token-view');

    fireEvent.click(await screen.findByRole('button', { name: 'Preview' }));
    // The DOCX bytes fetch went out with the preview=1 flag (inline disposition,
    // allowed for VIEW-only links) — and never as a real download.
    await waitFor(() => {
      const fetchCalls = (globalThis.fetch as unknown as { mock: { calls: unknown[][] } }).mock.calls;
      expect(fetchCalls.some((c) => String(c[0]).includes('preview=1'))).toBe(true);
      expect(fetchCalls.some((c) => String(c[0]).includes('preview=1') === false && String(c[0]).includes('download=1'))).toBe(false);
    });
  });
});
