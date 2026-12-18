import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ConnectorsPrompt from './ConnectorsPrompt';

const connector = vi.hoisted(() => ({
  status: vi.fn(),
}));
vi.mock('../../lib/api/connector', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/connector')>();
  return { ...actual, connectorApi: connector };
});
vi.mock('../auth/store', () => ({
  useAuthStore: (selector: (state: { hasPermission: () => boolean }) => unknown) =>
    selector({ hasPermission: () => true }),
}));

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

function renderPrompt(props: { preview?: boolean } = {}) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  // The prompt links to /connections (a react-router <Link>) — mount it in
  // a router like the real app does (App's BrowserRouter).
  const utils = render(
    <MemoryRouter initialEntries={['/dashboard']}>
      <QueryClientProvider client={queryClient}>
        <ConnectorsPrompt {...props} />
      </QueryClientProvider>
    </MemoryRouter>
  );
  return { ...utils, queryClient };
}

function statusRows(status: string) {
  return [
    {
      connectionId: 'c1',
      sourceType: 'xero',
      sourceName: null,
      status,
      scope: null,
      lastSyncedAt: null,
      lastError: null,
      createdAt: '2026-01-01',
    },
  ];
}

describe('ConnectorsPrompt — the §5.2 dashboard prompt', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('shows while the firm has no connected source, and links to the page', async () => {
    connector.status.mockResolvedValue(statusRows('ERROR'));
    renderPrompt();

    // An ERROR row is NOT "connected" — the prompt stays up, pointing at
    // the Connections page (the designed reconnect path).
    expect(await screen.findByText('Connect a document source')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Connect a source' })).toHaveAttribute('href', '/connections');
    expect(connector.status).toHaveBeenCalled();
  });

  it('goes away once at least one source is connected (§5.2 "until ≥1 source")', async () => {
    connector.status.mockResolvedValue(statusRows('CONNECTED'));
    const { container, queryClient } = renderPrompt();

    // Settle the (mocked) query, then assert the prompt rendered nothing.
    // (TanStack v5 QueryState discriminator is `.status`, not `.state`.)
    await waitFor(() => {
      expect(queryClient.getQueryState(['connectors', 'status'])?.status).toBe('success');
    });
    await waitFor(() => {
      expect(container.firstElementChild).toBeNull();
    });
  });

  it('never fetches (or renders) in preview mode', () => {
    const { container } = renderPrompt({ preview: true });
    expect(container.firstElementChild).toBeNull();
    expect(connector.status).not.toHaveBeenCalled();
  });
});
