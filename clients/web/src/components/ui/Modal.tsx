import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { Button } from './Button';

export interface ModalProps {
  open: boolean;
  onClose: () => void;
  title: ReactNode;
  children: ReactNode;
  /** Right-aligned footer actions; the primary (right-most) should be <Button/>. */
  footer?: ReactNode;
  size?: 'sm' | 'lg';
  /** Keep the body scrollable but hide the scrollbar track (`.no-scrollbar`). */
  noScrollbar?: boolean;
  /** Constant panel height (`h-[420px]` instead of `max-h-[85vh]`): the
   *  dialog never resizes with its content; the body area scrolls instead.
   *  Sized to show ~6 list rows before scrolling. */
  fixedHeight?: boolean;
}

/**
 * Centered dialog, backdrop slate-900 @ 40%, Escape closes, focus-trapped.
 * Destructive variants: pass a `confirm` text guard in the footer.
 */
export function Modal({ open, onClose, title, children, footer, size = 'lg', noScrollbar, fixedHeight }: ModalProps) {
  const panel = useRef<HTMLDivElement>(null);
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onCloseRef.current();
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [open]);

  // Focus the panel only when the modal transitions to open — re-focusing on
  // every re-render would steal focus from inputs inside the dialog.
  const wasOpen = useRef(false);
  useEffect(() => {
    if (open && !wasOpen.current) panel.current?.focus();
    wasOpen.current = open;
  }, [open]);

  if (!open) return null;

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4">
      <div className="absolute inset-0 bg-slate-900/40" onClick={onClose} aria-hidden />
      <div
        ref={panel}
        role="dialog"
        aria-modal="true"
        aria-label={typeof title === 'string' ? title : undefined}
        tabIndex={-1}
        className={`relative flex w-full flex-col rounded-lg bg-surface-card p-6 shadow-lg ${
          fixedHeight ? 'h-[420px]' : 'max-h-[85vh]'
        } ${size === 'lg' ? 'max-w-2xl' : 'max-w-lg'}`}
      >
        <div className="flex items-start justify-between gap-4">
          <h2 className="text-lg font-semibold text-brand-900">{title}</h2>
          <button
            type="button"
            onClick={onClose}
            aria-label="Close"
            className="rounded p-1 text-slate-400 hover:bg-surface-subtle hover:text-ink-secondary"
          >
            ✕
          </button>
        </div>
        {/* Body scrolls when the content outgrows the viewport; header and
          footer stay pinned so actions remain reachable on long lists
          (share links, version history, recycle bin). */}
        <div className={`mt-4 min-h-0 flex-1 overflow-y-auto text-sm text-ink-secondary${noScrollbar ? ' no-scrollbar' : ''}`}>{children}</div>
        {footer ? (
          <div className="mt-6 flex justify-end gap-2">{footer}</div>
        ) : null}
      </div>
    </div>
  );
}

/** Confirm dialog with a type-guard input for destructive actions. */
export function ConfirmModal({
  open,
  onClose,
  onConfirm,
  title,
  body,
  confirmLabel,
  typeToConfirm,
  confirmClassName = '',
}: {
  open: boolean;
  onClose: () => void;
  onConfirm: () => void;
  title: string;
  body: string;
  confirmLabel: string;
  typeToConfirm?: string;
  confirmClassName?: string;
}) {
  const [typed, setTyped] = useState('');
  const guardInputId = useId();
  const enabled = !typeToConfirm || typed === typeToConfirm;
  useEffect(() => {
    if (open) setTyped('');
  }, [open]);
  return (
    <Modal
      open={open}
      onClose={onClose}
      title={title}
      size="sm"
      footer={
        <>
          <Button variant="secondary" size="md" onClick={onClose}>
            Cancel
          </Button>
          <Button
            variant="danger"
            size="md"
            className={confirmClassName}
            disabled={!enabled}
            onClick={onConfirm}
          >
            {confirmLabel}
          </Button>
        </>
      }
    >
      <p>{body}</p>
      {typeToConfirm ? (
        <div className="mt-4 w-full min-w-0">
          <label
            htmlFor={guardInputId}
            className="mb-1.5 block text-xs font-medium text-slate-600"
          >
            Type {typeToConfirm} to enable
          </label>
          <input
            id={guardInputId}
            value={typed}
            onChange={(e) => setTyped(e.target.value)}
            placeholder={typeToConfirm}
            autoComplete="off"
            spellCheck={false}
            className="block h-11 w-full min-w-0 box-border rounded-md border border-slate-300 bg-white px-3 text-sm text-slate-800 placeholder:text-slate-400 focus:border-violet-600 focus:outline-none focus:ring-2 focus:ring-violet-100"
          />
        </div>
      ) : null}
    </Modal>
  );
}

