// ── Rename ──────────────────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useEffect, useRef, useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { filesApi, type DocumentResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';
import { docDisplayName } from './shared';

export function RenameModal({
  document,
  onClose,
  onDone,
}: {
  document: DocumentResponse;
  onClose: () => void;
  onDone: () => void;
}) {
  // Prefill the DISPLAY name (a connector import's original_name carries the
  // full Drive provenance path; the user renames the file's actual name).
  const displayName = docDisplayName(document.originalName);
  const [name, setName] = useState(displayName);
  const [touched, setTouched] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);

  const mut = useMutation({
    mutationFn: () => filesApi.renameDocument(document.clientFileId, document.id, name),
    onSuccess: () => {
      onClose();
      onDone();
    },
  });

  // Figma "Sprint 3 — Rename document" (150:703) is a firm-styled card, so
  // Escape closes it and the input grabs focus on mount. (`window.` — the
  // `document` prop below shadows the global Document.)
  useEffect(() => {
    inputRef.current?.focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  // Blank / whitespace-only or an unchanged name is a no-op rename — block it.
  const trimmed = name.trim();
  const extension = (value: string) => value.slice(value.lastIndexOf('.') < 0 ? value.length : value.lastIndexOf('.')).toLowerCase();
  const invalidExtension = extension(trimmed) !== extension(document.originalName) || trimmed.length === extension(trimmed).length;
  const canSave =
    !invalidExtension && trimmed.length > 0 && trimmed !== displayName && !mut.isPending;

  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget && !mut.isPending) onClose(); }}>
      <div className="fd-dialog-rename" role="dialog" aria-modal="true" aria-label="Rename document">
        <h3>Rename document</h3>
        <p className="fd-dialog-rename-current">Current name: {displayName}</p>

        <label className="fd-dialog-rename-label" htmlFor="fd-rename-input">
          New filename
        </label>
        <input
          id="fd-rename-input"
          ref={inputRef}
          className="fd-dialog-rename-input"
          value={name}
          onChange={(e) => {
            setName(e.target.value);
            setTouched(true);
          }}
        />
        {touched && trimmed.length === 0 ? (
          <p className="fd-dialog-rename-error">Enter a new filename.</p>
        ) : touched && invalidExtension ? (
          <p role="alert" className="fd-dialog-rename-error">Keep the original file extension {extension(document.originalName)}.</p>
        ) : mut.error ? (
          <p className="fd-dialog-rename-error">{apiErrorDetail(mut.error)}</p>
        ) : null}

        <div className="fd-dialog-rename-actions">
          <button type="button" className="fd-dialog-btn" onClick={onClose}>
            Cancel
          </button>
          <button
            type="button"
            className="fd-dialog-btn fd-dialog-rename-save"
            disabled={!canSave}
            onClick={() => mut.mutate()}
          >
            {mut.isPending ? 'Saving…' : 'Save name'}
          </button>
        </div>
      </div>
    </div>
  );
}
