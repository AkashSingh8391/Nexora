// ── Confirm folder move (staged by the Smart Drive folder drag-and-drop) ───
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useEffect, useRef, useState } from 'react';
import { filesApi, type FolderResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';

/**
 * Confirmation dialog shown after a folder is dropped onto a destination
 * (or the root). Applies the move via `filesApi.moveFolder` (the existing
 * PUT /folders/{id} re-parent endpoint, with the explicit `parentChanged`
 * flag so a move BACK TO THE ROOT — parentId null — is expressible).
 * Sub-folders and their documents keep their relative position; the
 * backend rebuilds their paths and writes an audit record.
 */
export function MoveFolderConfirmModal({
  cfId,
  folder,
  dest,
  destName,
  onClose,
  onDone,
}: {
  cfId: string;
  folder: FolderResponse;
  /** The destination parent id, or null = the client-file root. */
  dest: string | null;
  /** Display name of the destination (null when moving to the root). */
  destName: string | null;
  onClose: () => void;
  onDone: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const dialogRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    dialogRef.current?.focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const run = async () => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await filesApi.moveFolder(cfId, folder.id, dest);
      onDone();
      onClose();
    } catch (e) {
      setError(apiErrorDetail(e));
    } finally {
      setBusy(false);
    }
  };

  const destLabel = destName ?? 'the root';
  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget && !busy) onClose(); }}>
      <div
        ref={dialogRef}
        tabIndex={-1}
        className="fd-dialog-move"
        role="dialog"
        aria-modal="true"
        aria-label={`Move ${folder.name}`}
      >
        <h3>Move folder?</h3>
        <p className="fd-dialog-move-subject">
          {folder.name} <span className="fd-dialog-move-arrow">→</span> {destLabel}
        </p>
        <p className="fd-dialog-move-line">
          Sub-folders and their documents keep their relative position — only this
          folder's location in the tree changes.
        </p>
        {error ? (
          <p className="fd-dialog-move-error" role="alert">
            {error}
          </p>
        ) : null}
        <div className="fd-dialog-move-actions">
          <button type="button" className="fd-dialog-btn" onClick={onClose}>
            Cancel
          </button>
          <button type="button" className="fd-dialog-move-confirm" disabled={busy} onClick={() => void run()}>
            {busy ? 'Moving…' : 'Move folder'}
          </button>
        </div>
      </div>
    </div>
  );
}
