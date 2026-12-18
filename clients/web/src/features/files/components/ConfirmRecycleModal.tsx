// ── Confirm recycle-bin move (Figma 153:626) ───────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useEffect, useRef, useState } from 'react';

/**
 * Figma "Sprint 3 — Confirm move to recycle bin" (153:626): a firm-styled
 * confirm card that stages any "send to recycle bin" action. The caller
 * supplies the title, the bold subject line (the file name / count), the
 * two explanatory lines, and an [onConfirm] callback that runs the actual
 * API call. Cancel closes without deleting; "Move to recycle bin" runs
 * [onConfirm] and the caller closes on success.
 */
export function ConfirmRecycleModal({
  title,
  subject,
  lines,
  onConfirm,
  onClose,
}: {
  title: string;
  subject: string;
  lines: string[];
  onConfirm: () => void | Promise<void>;
  onClose: () => void;
}) {
  const [busy, setBusy] = useState(false);

  // Escape cancels; the card is focusable so keyboard users can reach it.
  const dialogRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    dialogRef.current?.focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const confirm = async () => {
    if (busy) return;
    setBusy(true);
    try {
      await onConfirm();
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget && !busy) onClose(); }}>
      <div
        ref={dialogRef}
        tabIndex={-1}
        className="fd-dialog-recycle"
        role="dialog"
        aria-modal="true"
        aria-label={title}
      >
        <h3>{title}</h3>
        <p className="fd-dialog-recycle-subject">{subject}</p>
        {lines.map((l) => (
          <p key={l} className="fd-dialog-recycle-line">
            {l}
          </p>
        ))}
        <div className="fd-dialog-recycle-actions">
          <button type="button" className="fd-dialog-btn" onClick={onClose}>
            Cancel
          </button>
          <button
            type="button"
            className="fd-dialog-recycle-confirm"
            disabled={busy}
            onClick={() => void confirm()}
          >
            {busy ? 'Moving…' : 'Move to recycle bin'}
          </button>
        </div>
      </div>
    </div>
  );
}
