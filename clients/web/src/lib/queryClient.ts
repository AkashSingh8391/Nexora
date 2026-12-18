import { QueryClient } from '@tanstack/react-query';

/**
 * Shared QueryClient for the whole app.
 *
 * Tuned for a backend that SLEEPS when idle (Fargate auto-scaling):
 *  - transient 5xx (500/502/503/504 — the "first request after wake"
 *    window) keeps RETRYING in the background with backoff for up to
 *    ~2.5 minutes (12 attempts), which covers the Spring Boot cold
 *    start. While retrying, pages show their "Loading…" spinner, so the
 *    user never sees an error box just because the server was asleep;
 *  - real errors (4xx auth/validation) fail fast, first attempt;
 *  - no background refetch when the browser tab regains focus (that used
 *    to re-fire every cached query at a just-woken backend and flood
 *    the console with 502s);
 *  - `retryFailedQueries()` — the single entry point the "Try again"
 *    buttons use (only visible after retries are exhausted): re-attempts
 *    every query currently in an error state with one click.
 */

const TRANSIENT_STATUSES = new Set([500, 502, 503, 504]);

function httpStatus(e: unknown): number | undefined {
  // axios errors carry the status on `error.response.status`
  // (lib/api/error.ts helpers read it the same way).
  return (e as { response?: { status?: number } } | null)?.response?.status;
}

/** Quiet background retry until the waking backend answers (~2.5 min). */
function transientRetry(failureCount: number, error: unknown): boolean {
  const status = httpStatus(error);
  if (status !== undefined && !TRANSIENT_STATUSES.has(status)) return false;
  return status === undefined ? failureCount <= 1 : failureCount < 12;
}

function transientDelay(failureCount: number): number {
  return Math.min(1_500 * 2 ** (failureCount - 1), 15_000);
}

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 30_000,
      retry: transientRetry,
      retryDelay: transientDelay,
      refetchOnWindowFocus: false,
    },
    mutations: {
      // Same wake-window behaviour for one-shot calls (login-code, invites).
      retry: transientRetry,
      retryDelay: transientDelay,
    },
  },
});

/**
 * Re-attempt every cached query currently in an error state.
 * `refetchQueries({ type: 'failed' })` only touches the failing ones —
 * healthy caches stay untouched (no refetch storm on a woken backend).
 * Note: retried errors here bypass the quiet background retry above
 * (manual refetch resets the failure count), so it only shows up on
 * the "Try again" button — i.e. after the wake window already passed.
 */
export function retryFailedQueries() {
  // This @tanstack/react-query version predates the `type: 'failed'`
  // filter, so select the failing queries with a predicate instead.
  void queryClient.refetchQueries({ predicate: (q) => q.state.status === 'error' });
}
