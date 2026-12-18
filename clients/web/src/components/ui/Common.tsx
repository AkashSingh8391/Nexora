import type { ReactNode } from 'react';

export type AlertTone = 'error' | 'info' | 'success' | 'warning';

const ALERT: Record<AlertTone, string> = {
  error: 'border-red-200 bg-red-50 text-red-800',
  info: 'border-brand-100 bg-brand-50 text-brand-900',
  success: 'border-green-200 bg-green-50 text-green-800',
  warning: 'border-amber-200 bg-amber-50 text-amber-800',
};

/**
 * Inline validation / result alert (used on login errors, form errors).
 * Distinct from <Banner/>, which is the top-of-page account-status strip.
 */
export function Alert({ children, tone = 'error' }: { children: ReactNode; tone?: AlertTone }) {
  return <div className={`rounded-md border px-3 py-2 text-sm ${ALERT[tone]}`}>{children}</div>;
}

/** Page heading: title (title-lg) + optional one-line hint. */
export function SectionTitle({ children, hint }: { children: ReactNode; hint?: string }) {
  return (
    <div>
      <h1 className="text-2xl font-semibold text-brand-900">{children}</h1>
      {hint ? <p className="mt-1 text-sm text-slate-500">{hint}</p> : null}
    </div>
  );
}

/**
 * Generic failure notice (§15.2 error states: "500 shows the correlation
 * ref"). Inline counterpart of the design-QA `ErrorPage` — used on real
 * pages when a query/mutation fails. The `correlationId` (sent by
 * core-app on 500s) renders in a mono chip so support can trace the
 * failed action to the server log; `code` shows the HTTP status when
 * one is known.
 */
export interface ErrorNoticeProps {
  /** Short human title, e.g. "Could not load members". */
  title: string;
  /** Detail line — server message or a fallback. */
  message?: string;
  /** HTTP status, e.g. 500. Renders as a mono code chip. */
  code?: number;
  /** Correlation reference from the 500 response (X-Correlation-Id). */
  correlationId?: string;
  /** Optional retry handler; shows a "Try again" button. */
  onRetry?: () => void;
  /** Optional retry button label. */
  retryLabel?: string;
  className?: string;
}

export function ErrorNotice({
  title,
  message,
  code,
  correlationId,
  onRetry,
  retryLabel = 'Try again',
  className = '',
}: ErrorNoticeProps) {
  return (
    <div
      role="alert"
      className={`rounded-md border border-red-200 bg-red-50 px-3 py-2 text-sm text-red-800 ${className}`}
    >
      <div className="flex flex-wrap items-center gap-2">
        {code ? (
          <span className="rounded bg-red-100 px-1.5 py-0.5 font-mono text-[11px] font-semibold text-red-900">
            {code}
          </span>
        ) : null}
        <span className="font-medium">{title}</span>
      </div>
      {message ? <p className="mt-1 text-xs text-red-700">{message}</p> : null}
      {correlationId ? (
        <p className="mt-1 text-xs text-red-700">
          Reference:{' '}
          <code className="rounded bg-red-100 px-1 py-0.5 font-mono text-[11px] text-red-900">
            {correlationId}
          </code>
        </p>
      ) : null}
      {onRetry ? (
        <button
          type="button"
          onClick={onRetry}
          className="mt-2 rounded border border-red-300 bg-white px-2.5 py-1 text-xs font-medium text-red-800 hover:bg-red-50"
        >
          {retryLabel}
        </button>
      ) : null}
    </div>
  );
}
