import { createContext, useCallback, useContext, useMemo, useRef, useState, type ReactNode } from 'react';

export type ToastKind = 'info' | 'success' | 'error';

export interface ToastItem {
  id: number;
  kind: ToastKind;
  title: string;
  detail?: string;
  /** Errors never auto-dismiss. */
  actionLabel?: string;
  onAction?: () => void;
}

interface ToastApi {
  push: (kind: ToastKind, title: string, detail?: string, action?: { label: string; onAction: () => void }) => void;
  dismiss: (id: number) => void;
}

const ToastContext = createContext<ToastApi | null>(null);

export function useToast(): ToastApi {
  const ctx = useContext(ToastContext);
  if (!ctx) throw new Error('useToast must be used within <ToastProvider>');
  return ctx;
}

const ACCENT: Record<ToastKind, string> = {
  info: 'bg-info',
  success: 'bg-success',
  error: 'bg-danger',
};
const ICON: Record<ToastKind, string> = {
  info: 'i',
  success: '✓',
  error: '!',
};

/**
 * Top-right stack. 320–360 wide, 200ms in/out, max 3 visible, error = sticky
 * (no auto-dismiss). This is the app-wide notification surface — security
 * events (new-device login, OTP sent, role change) land here AND in the audit
 * log on the server.
 */
export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<ToastItem[]>([]);
  const idRef = useRef(0);
  const timers = useRef<Map<number, ReturnType<typeof setTimeout>>>(new Map());

  const dismiss = useCallback((id: number) => {
    setToasts((t) => t.filter((x) => x.id !== id));
    const timer = timers.current.get(id);
    if (timer) {
      clearTimeout(timer);
      timers.current.delete(id);
    }
  }, []);

  const push = useCallback<ToastApi['push']>((kind, title, detail, action) => {
    const id = ++idRef.current;
    const item: ToastItem = { id, kind, title, detail, actionLabel: action?.label, onAction: action?.onAction };
    setToasts((t) => [...t, item].slice(-3)); // cap at 3 visible
    if (kind !== 'error') {
      timers.current.set(id, setTimeout(() => dismiss(id), 5000));
    }
  }, [dismiss]);

  const api = useMemo(() => ({ push, dismiss }), [push, dismiss]);

  return (
    <ToastContext.Provider value={api}>
      {children}
      <div className="pointer-events-none fixed right-4 top-4 z-[60] flex w-80 flex-col gap-2" role="region" aria-label="Notifications">
        {toasts.map((t) => (
          <div
            key={t.id}
            className="pointer-events-auto animate-slidein relative overflow-hidden rounded-lg border border-line bg-surface-card p-3 shadow-md"
            role={t.kind === 'error' ? 'alert' : 'status'}
          >
            <span className={`absolute left-0 top-0 h-full w-0.5 ${ACCENT[t.kind]}`} aria-hidden />
            <div className="flex items-start gap-3 pl-2">
              <span className={`mt-0.5 flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-[11px] font-bold text-white ${ACCENT[t.kind]}`}>
                {ICON[t.kind]}
              </span>
              <div className="min-w-0 flex-1">
                <p className="text-sm font-medium text-ink">{t.title}</p>
                {t.detail ? <p className="mt-0.5 text-xs text-slate-500">{t.detail}</p> : null}
                {t.actionLabel ? (
                  <button
                    type="button"
                    onClick={() => {
                      t.onAction?.();
                      dismiss(t.id);
                    }}
                    className="mt-1.5 text-xs font-medium text-brand-600 hover:text-brand-500"
                  >
                    {t.actionLabel}
                  </button>
                ) : null}
              </div>
              <button type="button" onClick={() => dismiss(t.id)} aria-label="Dismiss" className="text-xs text-slate-400 hover:text-ink">
                ✕
              </button>
            </div>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  );
}
