import axios from 'axios';
import { useAuthStore } from '@/features/auth/store';

/**
 * axios client for the identity-service auth routes.
 *
 * Two interceptors work together:
 *
 *  Request — attach the live access token from the auth store. Public auth
 *  calls simply omit the header (there is no token to send).
 *
 *  Response — 401 auto-recovery (Sprint 2 session handling). A 401 on any
 *  NON-auth route means the access token expired; we refresh transparently
 *  (via the store's `refresh` action, which persists the new pair) and retry
 *  the original request ONCE with the new token.
 *
 *  - The `/api/v1/auth` prefix is deliberately EXEMPT: a 401 there means the
 *    session is dead (MFA challenge, expired refresh, or revoked) and the UI
 *    surfaces it — no silent refresh, no retry.
 *  - Concurrent 401s share a single in-flight refresh so N simultaneous
 *    requests trigger ONE refresh, not N.
 *  - A failed refresh ends the session: the store's `logout` action (which
 *    also revokes on the server) clears the tokens and the request rejects.
 *  - A retried request is never retried a second time.
 */
const instance = axios.create();

function isAuthPath(url?: string): boolean {
  return !!url && url.includes('/api/v1/auth');
}

// Attach the current access token to every request.
instance.interceptors.request.use((config) => {
  const token = useAuthStore.getState().accessToken;
  if (token) config.headers.Authorization = `Bearer ${token}`;
  return config;
});

// Configs already retried once — a second 401 on the retry is final.
type RetryConfig = import('axios').InternalAxiosRequestConfig & { _haawksRetried?: boolean };
// Single in-flight refresh so concurrent 401s don't each fire one.
let refreshing: Promise<string | null> | null = null;

instance.interceptors.response.use(
  (response) => response,
  async (error: unknown) => {
    if (!axios.isAxiosError(error)) return Promise.reject(error);
    const original = error.config as RetryConfig | undefined;
    if (!original) return Promise.reject(error);

    const is401 = error.response?.status === 401;
    const canRecover =
      is401 && !isAuthPath(original.url) && !original._haawksRetried;

    const state = useAuthStore.getState();
    if (canRecover && state.refreshToken) {
      if (!refreshing) {
        refreshing = state
          .refresh(state.refreshToken)
          .then((ok) => (ok ? useAuthStore.getState().accessToken : null))
          .finally(() => {
            refreshing = null;
          });
      }

      const newToken = await refreshing;
      if (newToken) {
        original._haawksRetried = true;
        // The retry re-runs the request interceptor, which reattaches the
        // fresh token from the store; set it directly too so the header is
        // correct even if the interceptor is bypassed.
        original.headers.Authorization = `Bearer ${newToken}`;
        return instance.request(original);
      }
      // Refresh failed → end the session (clears tokens + server logout).
      await state.logout();
    }

    return Promise.reject(error);
  },
);

export const authClient = instance;
