import { forwardRef, useState, type InputHTMLAttributes, type ReactNode, type SelectHTMLAttributes } from 'react';

// ── Field primitives ───────────────────────────────────────────────────────
export interface InputProps extends InputHTMLAttributes<HTMLInputElement> {
  label?: string;
  error?: string;
  hint?: string;
}

const inputBase =
  'w-full rounded-md border border-line bg-surface-card px-3 text-sm text-ink placeholder:text-slate-400 transition-colors duration-fast focus:border-line-focus disabled:cursor-not-allowed disabled:bg-surface-subtle disabled:text-slate-400';

function Field({ label, error, hint, children }: { label?: string; error?: string; hint?: string; children: ReactNode }) {
  return (
    <div>
      {label ? <label className="mb-1 block text-xs font-medium text-ink-secondary">{label}</label> : null}
      {children}
      {error ? (
        <p className="mt-1 flex items-center gap-1 text-xs text-danger">
          <span aria-hidden>⚠</span>
          {error}
        </p>
      ) : hint ? (
        <p className="mt-1 text-xs text-slate-400">{hint}</p>
      ) : null}
    </div>
  );
}

export const Input = forwardRef<HTMLInputElement, InputProps>(function Input(
  { label, error, hint, className = '', ...props },
  ref,
) {
  return (
    <Field label={label} error={error} hint={hint}>
      <input
        ref={ref}
        aria-invalid={error ? true : undefined}
        className={`${inputBase} h-9 ${error ? 'border-danger' : ''} ${className}`}
        {...props}
      />
    </Field>
  );
});

export interface SelectProps extends SelectHTMLAttributes<HTMLSelectElement> {
  label?: string;
  hint?: string;
}

export const Select = forwardRef<HTMLSelectElement, SelectProps>(function Select(
  { label, hint, className = '', children, ...props },
  ref,
) {
  return (
    <Field label={label} hint={hint}>
      <div className="relative">
        <select ref={ref} className={`${inputBase} h-9 appearance-none pr-8 ${className}`} {...props}>
          {children}
        </select>
        <span className="pointer-events-none absolute right-3 top-1/2 -translate-y-1/2 text-xs text-slate-400" aria-hidden>
          ▾
        </span>
      </div>
    </Field>
  );
});

// ── OTP (mono, auto-advance) ────────────────────────────────────────────────
export interface OtpInputProps {
  label?: string;
  value: string;
  onChange: (next: string) => void;
  onComplete?: (code: string) => void;
  length?: number;
  disabled?: boolean;
}

/** N mono cells, auto-advance, backspace-to-previous. Digits only. */
export function OtpInput({ label, value, onChange, onComplete, length = 6, disabled }: OtpInputProps) {
  const cells = Array.from({ length }, (_, i) => value[i] ?? '');
  function setAt(i: number, ch: string) {
    const next = cells.slice();
    next[i] = ch;
    const merged = next.join('').slice(0, length);
    onChange(merged);
    if (merged.length === length) onComplete?.(merged);
  }
  return (
    <div className="space-y-1">
      {label ? <label className="block text-xs font-medium text-ink-secondary">{label}</label> : null}
      <div className="flex gap-1.5">
        {cells.map((ch, i) => (
          <input
            key={i}
            inputMode="numeric"
            maxLength={1}
            value={ch}
            disabled={disabled}
            aria-label={`Digit ${i + 1}`}
            onChange={(e) => {
              const v = e.target.value.replace(/\D/g, '');
              if (v) setAt(i, v[v.length - 1]);
            }}
            onKeyDown={(e) => {
              if (e.key === 'Backspace' && !cells[i] && i > 0) {
                const next = cells.slice();
                next[i - 1] = '';
                onChange(next.join(''));
              }
            }}
            className="h-11 w-10 rounded-md border border-line bg-surface-card text-center font-mono text-base text-ink focus:border-line-focus disabled:bg-surface-subtle disabled:text-slate-400"
          />
        ))}
      </div>
    </div>
  );
}

// ── Checkbox / Radio / Toggle ──────────────────────────────────────────────
export interface ToggleProps {
  checked: boolean;
  onChange: (v: boolean) => void;
  label?: string;
  disabled?: boolean;
}

export function Toggle({ checked, onChange, label, disabled }: ToggleProps) {
  return (
    <label className={`inline-flex items-center gap-2 text-sm ${disabled ? 'cursor-not-allowed opacity-50' : 'cursor-pointer'}`}>
      <button
        type="button"
        role="switch"
        aria-checked={checked}
        disabled={disabled}
        onClick={() => onChange(!checked)}
        className={`relative h-5 w-9 shrink-0 rounded-full transition-colors duration-fast ${checked ? 'bg-brand-600' : 'bg-slate-200'}`}
      >
        <span className={`absolute top-0.5 h-4 w-4 rounded-full bg-white shadow-sm transition-all duration-fast ${checked ? 'left-[18px]' : 'left-0.5'}`} />
      </button>
      {label ?? null}
    </label>
  );
}

// ── Password with strength + show/hide ─────────────────────────────────────
export interface PasswordInputProps extends Omit<InputProps, 'type' | 'value' | 'onChange'> {
  value: string;
  onChange: (v: string) => void;
}

export function PasswordInput({ label, error, hint, value, onChange, ...props }: PasswordInputProps) {
  const [show, setShow] = useState(false);
  const bars = value.length >= 12 ? 3 : value.length >= 8 ? 2 : value.length >= 1 ? 1 : 0;
  const barColor = ['bg-slate-200', 'bg-danger', 'bg-warning', 'bg-success'];
  return (
    <div className="space-y-1">
      {label ? <label className="block text-xs font-medium text-ink-secondary">{label}</label> : null}
      <div className="relative">
        <input
          type={show ? 'text' : 'password'}
          value={value}
          onChange={(e) => onChange(e.target.value)}
          className={`${inputBase} h-9 pr-12`}
          {...props}
        />
        <button
          type="button"
          onClick={() => setShow((s) => !s)}
          aria-label={show ? 'Hide password' : 'Show password'}
          className="absolute right-2 top-1/2 -translate-y-1/2 rounded px-1 text-xs text-slate-400 hover:text-ink-secondary"
        >
          {show ? 'hide' : 'show'}
        </button>
      </div>
      {value ? (
        <div className="flex items-center gap-1" aria-hidden>
          {[0, 1, 2].map((i) => (
            <span key={i} className={`h-1 w-8 rounded-full ${i < bars ? barColor[bars] : 'bg-slate-200'}`} />
          ))}
        </div>
      ) : null}
      {error ? <p className="text-xs text-danger">{error}</p> : hint ? <p className="text-xs text-slate-400">{hint}</p> : null}
    </div>
  );
}
