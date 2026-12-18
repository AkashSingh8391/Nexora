import axios, { AxiosError } from 'axios';

/**
 * Error-shape helpers for the UI layer.
 *
 * `http.ts` / `authClient` collapse axios failures into a plain
 * `Error(message)`, while the react-query layer also hands us the raw
 * `AxiosError`. These helpers accept `unknown` and extract the same three
 * things in either case:
 *
 *   - the server message (with fallbacks),
 *   - the HTTP status code,
 *   - the correlation reference (core-app 500s carry `correlationId`
 *     in the body; 500s are the only place it's shown, §15.2).
 *
 * All three are safe to call on `null` / non-Error values.
 */

interface ApiBody {
  error?: string;
  message?: string;
  /** Present on unhandled core-app 500s (CorrelationIdFilter). */
  correlationId?: string;
}

function asAxios(e: unknown): AxiosError<ApiBody> | null {
  return axios.isAxiosError(e) ? e : null;
}

function fallbackMessage(): string {
  const isBrowser = typeof window !== 'undefined';
  if (isBrowser && navigator.onLine === false) return 'You are offline.';
  if (isBrowser && !window.location.hostname) return 'Open the app through the dev server (npm run dev).';
  return 'Request failed. Check your connection and try again.';
}

/** Human-readable detail: server message, or a sensible offline/fallback line. */
export function apiErrorDetail(e: unknown): string {
  const ax = asAxios(e);
  const body = ax?.response?.data;
  if (body && typeof body.message === 'string' && body.message) return body.message;
  if (body && typeof body.error === 'string' && body.error && !ax) return body.error;
  if (ax?.response?.status === 403) return 'You don’t have permission to do this. Ask your firm admin to grant access.';
  if (e instanceof Error && e.message) return e.message;
  return fallbackMessage();
}

/** HTTP status code (500, 403, …), or 0 when the request never reached the server. */
export function apiStatusOf(e: unknown): number {
  return asAxios(e)?.response?.status ?? 0;
}

/** Correlation reference for the error, when the backend returned one (500s). */
export function apiRefOf(e: unknown): string | undefined {
  return asAxios(e)?.response?.data?.correlationId;
}
