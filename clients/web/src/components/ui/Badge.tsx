import type { ReactNode } from 'react';

export type BadgeTone = 'default' | 'success' | 'warning' | 'danger' | 'info' | 'brand';

const TONES: Record<BadgeTone, string> = {
  default: 'bg-slate-100 text-ink-secondary',
  success: 'bg-green-100 text-green-800',
  warning: 'bg-amber-100 text-amber-800',
  danger: 'bg-red-100 text-red-800',
  info: 'bg-sky-100 text-sky-800',
  brand: 'bg-brand-100 text-brand-900',
};

/** Role / status / file-type chips. `mono` for code-like values (PDF, IDs). */
export function Badge({ children, tone = 'default', mono, className = '' }: { children: ReactNode; tone?: BadgeTone; mono?: boolean; className?: string }) {
  return (
    <span className={`inline-flex items-center rounded-full px-2 py-0.5 text-xs font-medium ${TONES[tone]} ${mono ? 'font-mono tracking-tight' : ''} ${className}`}>
      {children}
    </span>
  );
}

/** Map a role name to the tone the Figma spec assigns it. */
export function roleTone(role: string | undefined | null): BadgeTone {
  switch (role?.toUpperCase()) {
    case 'FIRM_ADMIN':
    case 'ADMIN':
    case 'SYSTEM_ADMIN':
      return 'brand';
    case 'READ_ONLY':
      return 'warning';
    case 'CLIENT':
      return 'info';
    default:
      return 'default';
  }
}
