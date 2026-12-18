import type { ReactNode } from 'react';

export type BannerTone = 'warning' | 'danger' | 'info' | 'success';

export interface BannerProps {
  tone?: BannerTone;
  title?: string;
  children?: ReactNode;
  /** Trailing action (e.g. "Finish ›", "Sign out"). */
  action?: { label: string; onClick: () => void };
  /** Dismissible shows an ✕. */
  dismissible?: boolean;
  onDismiss?: () => void;
}

const TONES: Record<BannerTone, { wrap: string; icon: string; iconBg: string }> = {
  warning: { wrap: 'border-amber-200 bg-amber-50 text-amber-900', icon: '!', iconBg: 'bg-warning' },
  danger: { wrap: 'border-red-200 bg-red-50 text-red-800', icon: '!', iconBg: 'bg-danger' },
  info: { wrap: 'border-sky-200 bg-sky-50 text-sky-900', icon: 'i', iconBg: 'bg-info' },
  success: { wrap: 'border-green-200 bg-green-50 text-green-800', icon: '✓', iconBg: 'bg-success' },
};

/**
 * Account / status banners that overlay the shell content (PENDING, REJECTED,
 * SUSPENDED, read-only, session-expiry). Not separate pages — a suspended
 * user still sees the shell so the reason is legible.
 */
export function Banner({ tone = 'warning', title, children, action, dismissible, onDismiss }: BannerProps) {
  const t = TONES[tone];
  return (
    <div className={`flex items-center gap-3 rounded-lg border px-4 py-3 ${t.wrap}`} role="alert">
      <span className={`flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-[11px] font-bold text-white ${t.iconBg}`}>
        {t.icon}
      </span>
      <div className="min-w-0 flex-1">
        {title ? <p className="text-sm font-medium">{title}</p> : null}
        {children ? <p className="mt-0.5 text-xs opacity-90">{children}</p> : null}
      </div>
      {action ? (
        <button
          type="button"
          onClick={action.onClick}
          className="shrink-0 text-sm font-medium underline underline-offset-2 hover:opacity-80"
        >
          {action.label}
        </button>
      ) : null}
      {dismissible ? (
        <button type="button" onClick={onDismiss} aria-label="Dismiss" className="shrink-0 text-xs opacity-60 hover:opacity-100">
          ✕
        </button>
      ) : null}
    </div>
  );
}
