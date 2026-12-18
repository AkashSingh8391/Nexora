import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { AxiosError, type AxiosResponse, type InternalAxiosRequestConfig } from 'axios';
import { authClient } from './authClient';
import { useAuthStore } from '@/features/auth/store';
import * as api from '@/features/auth/api';
import type { TokenPair, UserInfo } from '@/features/auth/types';

/**
 * 401 auto-recovery (Sprint 2 session handling): expired access token
 * refreshes transparently and the request retries once; a dead refresh
 * ends the session and bounces to /login.
 */

// The store imports the `authApi` OBJECT (not the flat functions), so the mock
// must export `authApi` with its methods as the store's refresh/logout consume.
// `vi.hoisted` is required: vi.mock factories are hoisted above module
// variables, so the mocks must be created inside the hoist too.
const { refreshMock, logoutMock } = vi.hoisted(() => ({
  refreshMock: vi.fn(),
  logoutMock: vi.fn().mockResolvedValue(undefined),
}));
vi.mock('@/features/auth/api', () => ({
  authApi: {
    login: vi.fn(),
    register: vi.fn(),
    refresh: refreshMock,
    logout: logoutMock,
    sendOtp: vi.fn(),
    verifyOtp: vi.fn(),
    sendLoginCode: vi.fn(),
    verifyCode: vi.fn(),
  },
}));

function makeUser(overrides: Partial<UserInfo> = {}): UserInfo {
  return {
    id: 'u1',
    email: 'a@b.co',
    firstName: 'A',
    lastName: null,
    roleId: 'r1',
    roleName: 'FIRM_ADMIN',
    permissions: '["*"]',
    firmId: 'f1',
    tenantId: 't1',
    ...overrides,
  };
}

function makePair(accessToken: string, refreshToken: string, user: UserInfo = makeUser()): TokenPair {
  return { accessToken, refreshToken, expiresIn: 3600, user };
}

function makeAxiosError(config: InternalAxiosRequestConfig, status: number): AxiosError {
  const response = {
    data: {},
    status,
    statusText: status === 401 ? 'Unauthorized' : 'OK',
    headers: {},
    config,
  } as unknown as AxiosResponse;
  return new AxiosError(
    `Request failed with status code ${status}`,
    String(status),
    config,
    undefined,
    response
  );
}

type Recorded = { url?: string; authorization?: string | null };
let recorded: Recorded[] = [];

/** Adapter standing in for the network: 401 on the stale token, 200 on the fresh one. */
function wireAdapter() {
  recorded = [];
  authClient.defaults.adapter = (async (config: InternalAxiosRequestConfig) => {
    const auth =
      typeof config.headers?.Authorization === 'string'
        ? config.headers.Authorization
        : null;
    recorded.push({ url: config.url, authorization: auth });
    if (config.url?.includes('/api/v1/team/members')) {
      if (auth === 'Bearer new-token') {
        return { data: { ok: true }, status: 200, statusText: 'OK', headers: {}, config };
      }
      throw makeAxiosError(config, 401);
    }
    if (config.url?.includes('/api/v1/auth/login')) {
      // Auth-path 401: the interceptor must NOT auto-refresh/retry these.
      throw makeAxiosError(config, 401);
    }
    return { data: {}, status: 200, statusText: 'OK', headers: {}, config };
  }) as never;
}

beforeEach(() => {
  wireAdapter();
  useAuthStore.setState({
    user: makeUser({ permissions: '[]' }),
    accessToken: 'old-token',
    refreshToken: 'refresh-1',
    permissions: [],
    status: 'idle',
    error: null,
  });
  vi.mocked(api.authApi.refresh).mockReset();
  vi.mocked(api.authApi.logout).mockClear();
});

beforeAll(() => {
  // jsdom: navigation is not implemented; location.assign is a no-op that we
  // do not assert on (the logout store action is the observable contract).
});

describe('authClient 401 auto-recovery', () => {
  it('attaches the current access token', async () => {
    useAuthStore.setState({ accessToken: 'live-token' });
    // A plain 200 path (only /team/members 401s on the stale token).
    await authClient.get('/api/v1/team/roles');
    expect(recorded[recorded.length - 1]?.authorization).toBe('Bearer live-token');
  });

  it('refreshes on 401 and retries the original request once with the new token', async () => {
    vi.mocked(api.authApi.refresh).mockResolvedValue(makePair('new-token', 'refresh-2'));

    const { data } = await authClient.get('/api/v1/team/members');
    expect(data.ok).toBe(true);

    // Exactly one refresh for one 401.
    expect(api.authApi.refresh).toHaveBeenCalledTimes(1);
    expect(api.authApi.refresh).toHaveBeenCalledWith('refresh-1');

    // Two network calls: the 401 one, then the retry carrying the NEW token.
    const teamCalls = recorded.filter((r) => r.url?.includes('/team/members'));
    expect(teamCalls).toHaveLength(2);
    expect(teamCalls[0].authorization).toBe('Bearer old-token');
    expect(teamCalls[1].authorization).toBe('Bearer new-token');

    // Store now holds the refreshed pair.
    expect(useAuthStore.getState().accessToken).toBe('new-token');
    expect(useAuthStore.getState().refreshToken).toBe('refresh-2');
  });

  it('fires a single refresh for concurrent 401s', async () => {
    vi.mocked(api.authApi.refresh).mockResolvedValue(
      makePair('new-token', 'refresh-2', makeUser({ permissions: '[]' }))
    );

    const results = await Promise.all([
      authClient.get('/api/v1/team/members'),
      authClient.get('/api/v1/team/members'),
      authClient.get('/api/v1/team/members'),
    ]);
    expect(results.map((r) => r.data.ok)).toEqual([true, true, true]);
    // 3 requests x 2 network calls (fail + retry) = 6, but ONE refresh.
    expect(api.authApi.refresh).toHaveBeenCalledTimes(1);
    expect(recorded.filter((r) => r.url?.includes('/team/members'))).toHaveLength(6);
  });

  it('logs out and rejects when the refresh itself fails', async () => {
    vi.mocked(api.authApi.refresh).mockRejectedValue(new Error('refresh token expired'));

    await expect(authClient.get('/api/v1/team/members')).rejects.toThrow();

    // Session cleared + logout API called with the refresh token.
    expect(api.authApi.logout).toHaveBeenCalledTimes(1);
    expect(useAuthStore.getState().accessToken).toBeNull();
    expect(useAuthStore.getState().refreshToken).toBeNull();
    // No retry was ever attempted.
    expect(recorded.filter((r) => r.url?.includes('/team/members'))).toHaveLength(1);
  });

  it('never auto-refreshes auth-endpoint 401s', async () => {
    vi.mocked(api.authApi.refresh).mockResolvedValue(
      makePair('new-token', 'refresh-2', makeUser({ permissions: '[]' }))
    );

    await expect(authClient.post('/api/v1/auth/login', {})).rejects.toThrow();
    expect(api.authApi.refresh).not.toHaveBeenCalled();
  });

  it('does not retry twice for a single request', async () => {
    vi.mocked(api.authApi.refresh).mockResolvedValue(
      makePair('new-token', 'refresh-2', makeUser({ permissions: '[]' }))
    );
    await authClient.get('/api/v1/team/members');
    const teamCalls = recorded.filter((r) => r.url?.includes('/team/members'));
    // fail(401) + retry(200) only — a second 401 would have meant _retried=true.
    expect(teamCalls).toHaveLength(2);
  });
});
