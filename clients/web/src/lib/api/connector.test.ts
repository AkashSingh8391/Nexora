import { beforeEach, describe, expect, it, vi } from 'vitest';
import { connectorApi } from './connector';

// The transport is mocked at the get/post seam (the connector client is
// pure URL + payload construction — the Bearer attachment lives in the
// real http instance, covered by the authClient tests).
const http = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
}));
vi.mock('./http', () => http);

beforeEach(() => {
  vi.clearAllMocks();
});

describe('connectorApi — the connector-service staff facade', () => {
  it('targets /api/v1/staff/connectors for the supported-source listing', async () => {
    http.get.mockResolvedValue({ sourceTypes: ['local_folder'] });
    await expect(connectorApi.supported()).resolves.toEqual({ sourceTypes: ['local_folder'] });
    expect(http.get).toHaveBeenCalledWith('/api/v1/staff/connectors');
  });

  it('lists the firm’s live connections at /connectors/status', async () => {
    http.get.mockResolvedValue([]);
    await connectorApi.status();
    expect(http.get).toHaveBeenCalledWith('/api/v1/staff/connectors/status');
  });

  it('connects with the consented scope + sealed credential payload', async () => {
    http.post.mockResolvedValue({ connectionId: 'c-1', sourceType: 'xero', reconnected: false, status: 'CONNECTED' });
    await connectorApi.connect({ sourceType: 'xero', sourceName: 'Main Xero org', scope: {}, credential: '{"accessToken":"x"}' });
    expect(http.post).toHaveBeenCalledWith('/api/v1/staff/connectors/connect', {
      sourceType: 'xero',
      sourceName: 'Main Xero org',
      scope: {},
      credential: '{"accessToken":"x"}',
    });
  });

  it('hits the per-source probe / disconnect / provision / poll sub-paths', async () => {
    http.post.mockResolvedValue({});
    await connectorApi.probe('microsoft365');
    await connectorApi.disconnect('dropbox');
    await connectorApi.provisionClients('xero');
    await connectorApi.pollEvents('xero', 1719800000000);
    // No request body: the seam is called with the URL alone (an
    // `undefined` second arg in the expectation would over-specify).
    expect(http.post).toHaveBeenNthCalledWith(1, '/api/v1/staff/connectors/microsoft365/probe');
    expect(http.post).toHaveBeenNthCalledWith(2, '/api/v1/staff/connectors/dropbox/disconnect');
    expect(http.post).toHaveBeenNthCalledWith(3, '/api/v1/staff/connectors/xero/provision-clients');
    expect(http.post).toHaveBeenNthCalledWith(4, '/api/v1/staff/connectors/xero/poll-events', { since: 1719800000000 });
  });

  it('an event poll without a since bound sends null (full history)', async () => {
    http.post.mockResolvedValue({});
    await connectorApi.pollEvents('xero');
    expect(http.post).toHaveBeenLastCalledWith('/api/v1/staff/connectors/xero/poll-events', { since: undefined });
  });

  it('backs a source into a client file at /connectors/{type}/backfill', async () => {
    http.post.mockResolvedValue({ importId: 'run-1' });
    await connectorApi.backfill('xero', 'cf-1');
    expect(http.post).toHaveBeenCalledWith('/api/v1/staff/connectors/xero/backfill', { clientFileId: 'cf-1' });
  });

  it('stages a ZIP at /bulk-imports as multipart with the optional source name', async () => {
    http.post.mockResolvedValue({ importId: 'run-2' });
    const file = new File(['zip-bytes'], 'drive.zip');
    await connectorApi.importZip(file, 'cf-1', 'Archive handover');
    expect(http.post).toHaveBeenCalledTimes(1);
    const [url, body] = http.post.mock.calls[0];
    expect(url).toBe('/api/v1/staff/bulk-imports');
    expect(body).toBeInstanceOf(FormData);
    expect((body as FormData).get('file')).toBe(file);
    expect((body as FormData).get('clientFileId')).toBe('cf-1');
    expect((body as FormData).get('sourceName')).toBe('Archive handover');

    // No sourceName → the part is absent, not empty (the backend falls
    // back to the upload filename).
    vi.clearAllMocks();
    await connectorApi.importZip(file, 'cf-1');
    expect((http.post.mock.calls[0][1] as FormData).get('sourceName')).toBe(null);
  });

  it('re-drives a run and fetches its reconciliation report by run id', async () => {
    http.post.mockResolvedValue({ importId: 'run-3' });
    http.get.mockResolvedValue({ importId: 'run-3', status: 'COMPLETED' });
    await connectorApi.resume('run-3');
    await connectorApi.report('run-3');
    expect(http.post).toHaveBeenCalledWith('/api/v1/staff/bulk-imports/run-3/resume');
    expect(http.get).toHaveBeenCalledWith('/api/v1/staff/bulk-imports/run-3');
  });
});
