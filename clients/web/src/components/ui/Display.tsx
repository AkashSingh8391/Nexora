import type { ReactNode } from 'react';

// ── Skeleton loading ────────────────────────────────────────────────────────
/** Shimmer placeholder. Mirror the final layout (list = 3 rows, table = 5×4). */
export function Skeleton({ rows = 3, className = '' }: { rows?: number; className?: string }) {
  return (
    <div className={`space-y-2 ${className}`} aria-busy="true" aria-label="Loading">
      {Array.from({ length: rows }).map((_, i) => (
        <div
          key={i}
          className="h-14 w-full rounded-md bg-[linear-gradient(90deg,rgb(241,245,249)_25%,rgb(226,232,240)_37%,rgb(241,245,249)_63%)] bg-[length:200px_100%] animate-shimmer"
          style={{ backgroundSize: '400px 100%' }}
        />
      ))}
    </div>
  );
}

/** Centered spinner for modal / block loads. */
export function Spinner({ label }: { label?: string }) {
  return (
    <div className="flex items-center justify-center gap-2 py-10 text-slate-400">
      <span className="h-6 w-6 animate-spin-slow rounded-full border-2 border-slate-300 border-t-brand-600" aria-hidden />
      {label ? <span className="text-sm">{label}</span> : null}
    </div>
  );
}

// ── Determinate progress (uploads) ──────────────────────────────────────────
export interface UploadProgressProps {
  filename: string;
  /** 0–100 */
  percent: number;
  onCancel?: () => void;
  resumable?: boolean;
}

export function UploadProgress({ filename, percent, onCancel, resumable }: UploadProgressProps) {
  return (
    <div className="rounded-md border border-line bg-surface-card px-4 py-3">
      <div className="flex items-center justify-between gap-2">
        <span className="truncate text-sm text-ink">{filename}</span>
        <div className="flex items-center gap-2">
          <span className="font-mono text-xs text-slate-500">{Math.round(percent)}%</span>
          {onCancel ? (
            <button type="button" onClick={onCancel} aria-label="Cancel upload" className="text-xs text-slate-400 hover:text-danger">
              ✕
            </button>
          ) : null}
        </div>
      </div>
      <div className="mt-2 h-1.5 w-full overflow-hidden rounded-full bg-brand-50">
        <div className="h-full rounded-full bg-brand-500 transition-all duration-fast" style={{ width: `${percent}%` }} />
      </div>
      {resumable ? <p className="mt-1.5 text-xs text-slate-400">Resumable · Go agent will retry on failure</p> : null}
    </div>
  );
}

// ── Tabs ────────────────────────────────────────────────────────────────────
export interface TabItem {
  id: string;
  label: string;
}

export function Tabs({ items, active, onChange }: { items: TabItem[]; active: string; onChange: (id: string) => void }) {
  return (
    <div role="tablist" className="flex gap-6 border-b border-line">
      {items.map((t) => {
        const isActive = t.id === active;
        return (
          <button
            key={t.id}
            role="tab"
            aria-selected={isActive}
            onClick={() => onChange(t.id)}
            className={`relative -mb-px px-1 pb-2 text-sm transition-colors duration-fast ${
              isActive ? 'font-medium text-brand-900' : 'text-slate-500 hover:text-ink'
            }`}
          >
            {t.label}
            {isActive ? <span className="absolute inset-x-0 -bottom-px h-0.5 bg-brand-600" aria-hidden /> : null}
          </button>
        );
      })}
    </div>
  );
}

// ── Empty state ─────────────────────────────────────────────────────────────
export function EmptyState({
  icon = '◫',
  title,
  description,
  action,
}: {
  icon?: ReactNode;
  title: string;
  description?: string;
  action?: ReactNode;
}) {
  return (
    <div className="flex flex-col items-center justify-center gap-3 rounded-lg border border-dashed border-slate-300 bg-surface-subtle px-6 py-12 text-center">
      <span className="flex h-12 w-12 items-center justify-center rounded-full bg-white text-xl text-slate-400 shadow-sm">{icon}</span>
      <div>
        <p className="text-base font-medium text-brand-900">{title}</p>
        {description ? <p className="mt-1 text-sm text-slate-500">{description}</p> : null}
      </div>
      {action ? <div className="mt-1">{action}</div> : null}
    </div>
  );
}

// ── Error / status pages (403 / 404 / 500) ─────────────────────────────────
export interface ErrorPageProps {
  code: string;
  title: string;
  body?: ReactNode;
  /** Mono reference / missing-permission tag. */
  tag?: string;
  primary?: ReactNode;
  secondary?: ReactNode;
}

export function ErrorPage({ code, title, body, tag, primary, secondary }: ErrorPageProps) {
  return (
    <div className="flex min-h-[60vh] flex-col items-center justify-center px-6 text-center">
      <p className="font-mono text-5xl font-semibold text-brand-900">{code}</p>
      <h1 className="mt-3 text-2xl font-semibold text-brand-900">{title}</h1>
      {tag ? (
        <code className="mt-2 rounded bg-surface-subtle px-1.5 py-0.5 font-mono text-xs text-ink">{tag}</code>
      ) : null}
      {body ? <p className="mt-2 max-w-md text-sm text-slate-500">{body}</p> : null}
      {(primary || secondary) && (
        <div className="mt-6 flex flex-wrap justify-center gap-2">
          {primary}
          {secondary}
        </div>
      )}
    </div>
  );
}
