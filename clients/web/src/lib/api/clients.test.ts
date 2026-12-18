import { beforeEach, describe, expect, it } from 'vitest';
import type { InternalAxiosRequestConfig } from 'axios';
import { authClient } from './authClient';
import { clientsApi } from './clients';

describe('clientsApi.changeStatus', () => {
  let request: { method?: string; url?: string; data?: string } | undefined;

  beforeEach(() => {
    request = undefined;
    authClient.defaults.adapter = (async (config: InternalAxiosRequestConfig) => {
      request = {
        method: config.method,
        url: config.url,
        data: config.data,
      };
      return {
        data: {
          id: 'client-1',
          name: 'Acme Ltd',
          status: 'INACTIVE',
          archived: false,
          updatedAt: '2026-01-01T00:00:00Z',
        },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      };
    }) as never;
  });

  it('uses PATCH with the status payload expected by the lifecycle endpoint', async () => {
    await clientsApi.changeStatus('client-1', 'INACTIVE');

    expect(request?.method).toBe('patch');
    expect(request?.url).toBe('/api/v1/clients/client-1/status');
    expect(JSON.parse(request?.data ?? '{}')).toEqual({ status: 'INACTIVE' });
  });
});
