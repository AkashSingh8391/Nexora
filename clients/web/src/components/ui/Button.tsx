import type { ButtonHTMLAttributes, ReactNode } from 'react';

export type ButtonVariant = 'primary' | 'secondary' | 'ghost' | 'danger' | 'success';
export type ButtonSize = 'sm' | 'md' | 'lg';

export interface ButtonProps extends ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: ButtonVariant;
  size?: ButtonSize;
  loading?: boolean;
  icon?: ReactNode;
}

const VARIANT: Record<ButtonVariant, string> = {
  // brand-600 for filled buttons (white on brand-500 is only 3.5:1, per DESIGN-SYSTEM.md)
  primary: 'bg-brand-600 text-ink-onbrand hover:bg-brand-500',
  secondary: 'border border-line bg-surface-card text-ink-secondary hover:bg-surface-subtle',
  ghost: 'text-ink-secondary hover:bg-surface-subtle',
  danger: 'bg-danger text-white hover:bg-red-700',
  success: 'bg-success text-white hover:bg-green-700',
};

const SIZE: Record<ButtonSize, string> = {
  sm: 'h-8 px-3 text-xs',
  md: 'h-9 px-4 text-sm',
  lg: 'h-11 px-5 text-sm',
};

/**
 * One primary CTA per screen. `loading` fixes the width so the label
 * swap never shifts layout.
 */
export function Button({ variant = 'primary', size = 'md', loading, icon, children, className = '', disabled, ...props }: ButtonProps) {
  return (
    <button
      className={`inline-flex items-center justify-center gap-2 rounded-md font-medium transition-colors duration-fast
        ${VARIANT[variant]} ${SIZE[size]}
        disabled:cursor-not-allowed disabled:bg-surface-subtle disabled:text-slate-400
        ${className}`}
      disabled={disabled || loading}
      {...props}
    >
      {loading ? (
        <span className="h-4 w-4 animate-spin-slow rounded-full border-2 border-current border-t-transparent" aria-hidden />
      ) : (
        icon ?? null
      )}
      {children}
    </button>
  );
}
