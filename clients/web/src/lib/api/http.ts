import axios, { AxiosError } from 'axios';
import { useAuthStore } from '@/features/auth/store';

/**
 * Same-origin axios client for the authenticated core-app endpoints
 * (team / audit / …). The dev server proxies `/api` to the backend; in
 * production the gateway owns that split — so no `baseURL` is needed.
 */
const instance = axios.create();

// Attach the current Bearer token at request time. The token lives in the
// persisted auth store; reading it lazily means a page kept open across a
// re-login still sends the fresh token.
instance.interceptors.request.use((config) => {
  const token = useAuthStore.getState().accessToken;
  if (token) config.headers.Authorization = `Bearer ${token}`;
  return config;
});

/** Body the backend error handler may return. */
interface ApiBody {
  error?: string;
  message?: string;
}

/** Collapse an axios failure into a plain Error carrying the server's message. */
function toError(err: unknown, fallback: string): Error {
  const ax = err as AxiosError<ApiBody>;
  const body = ax.response?.data;
  const message =
    (typeof body?.message === 'string' && body.message) ||
    (typeof body?.error === 'string' && body.error) ||
    ax.message ||
    fallback;
  return new Error(message);
}

/** Typed query objects (e.g. the search filters) pass through as `object` —
 *  axios stringifies their own enumerable properties, so the interface
 *  shape needs no index signature. */
export const get = <T>(url: string, params?: object): Promise<T> =>
  instance
    .get<T>(url, { params })
    .then((r) => r.data)
    .catch((e) => {
      throw toError(e, 'Request failed');
    });

export const post = <T>(url: string, body?: unknown): Promise<T> =>
  instance
    .post<T>(url, body)
    .then((r) => r.data)
    .catch((e) => {
      throw toError(e, 'Request failed');
    });

export const put = <T>(url: string, body?: unknown): Promise<T> =>
  instance
    .put<T>(url, body)
    .then((r) => r.data)
    .catch((e) => {
      throw toError(e, 'Request failed');
    });

export const del = <T = void>(url: string): Promise<T> =>
  instance
    .delete<T>(url)
    .then((r) => r.data as T)
    .catch((e) => {
      throw toError(e, 'Request failed');
    });
