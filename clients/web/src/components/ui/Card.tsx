import type { HTMLAttributes, ReactNode } from 'react';

export interface CardProps extends Omit<HTMLAttributes<HTMLDivElement>, 'title'> {
  /** Elevate above the page canvas (shadow-md). Off by default — shell chrome is flat. */
  elevated?: boolean;
  /** Card heading (rendered as an h2). Named `heading` to avoid clashing with the native `title` attr. */
  heading?: ReactNode;
  hint?: ReactNode;
  actions?: ReactNode;
}

/** Base surface: white, radius-lg, shadow-sm, border. The workhorse container. */
export function Card({ elevated, heading, hint, actions, children, className = '', ...props }: CardProps) {
  return (
    <div className={`rounded-lg border border-line bg-surface-card p-6 ${elevated ? 'shadow-md' : 'shadow-sm'} ${className}`} {...props}>
      {(heading || actions) && (
        <div className="mb-4 flex items-start justify-between gap-4">
          <div>
            {heading ? <h2 className="text-lg font-semibold text-brand-900">{heading}</h2> : null}
            {hint ? <p className="mt-1 text-sm text-slate-500">{hint}</p> : null}
          </div>
          {actions ? <div className="shrink-0">{actions}</div> : null}
        </div>
      )}
      {children}
    </div>
  );
}

/** Inset well inside a card: slate-50 fill, dashed border, rounded. */
export function Well({ children, className = '' }: { children: ReactNode; className?: string }) {
  return <div className={`rounded-md border border-dashed border-slate-300 bg-surface-subtle p-6 ${className}`}>{children}</div>;
}
