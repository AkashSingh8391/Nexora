// ── Create share link ───────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useEffect, useRef, useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { filesApi, type ShareLinkResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';

/**
 * Figma "Sprint 3 — Create share link" (135:167 form / 135:207 success):
 * a firm-styled dialog that mints an external link for a specific document
 * (from the ⋯ menu or a client-file head button) or a whole folder (from
 * the folder head). Recipient permission (View / Download), an expiry, and
 * optional password protection; on success the link is shown with a
 * copy-to-clipboard action.
 */
export function CreateShareLinkModal({
  cfId,
  target,
  onClose,
}: {
  cfId: string;
  target: {
    scope: 'DOCUMENT' | 'FOLDER';
    documentId?: string | null;
    folderId?: string | null;
    label: string;
    clientName: string;
  };
  onClose: () => void;
}) {
  const [access, setAccess] = useState<'VIEW' | 'DOWNLOAD'>('DOWNLOAD');
  const [expiryDays, setExpiryDays] = useState(7);
  const [password, setPassword] = useState('');
  const [created, setCreated] = useState<ShareLinkResponse | null>(null);
  const [copied, setCopied] = useState(false);
  const firstInputRef = useRef<HTMLSelectElement>(null);

  const mut = useMutation({
    mutationFn: () =>
      filesApi.createShareLink(cfId, {
        access,
        scope: target.scope,
        documentId: target.scope === 'DOCUMENT' ? target.documentId ?? null : null,
        folderId: target.scope === 'FOLDER' ? target.folderId ?? null : null,
        expiresAt:
          expiryDays > 0
            ? new Date(Date.now() + expiryDays * 86_400_000).toISOString()
            : null,
        password: password || undefined,
      }),
    onSuccess: (link) => {
      setCreated(link);
      setCopied(false);
    },
  });

  // Escape closes; focus the permission control on open.
  useEffect(() => {
    firstInputRef.current?.focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const copy = async () => {
    if (!created) return;
    try {
      await navigator.clipboard.writeText(created.url);
      setCopied(true);
    } catch {
      setCopied(false);
    }
  };

  // Success view (Figma 135:207).
  if (created) {
    return (
      <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget && !mut.isPending) onClose(); }}>
        <div
          className="fd-dialog-share"
          role="dialog"
          aria-modal="true"
          aria-label="Share link created"
        >
          <h3>Share link created</h3>
          <p className="fd-dialog-share-sub">{target.label}</p>
          <p className="fd-dialog-share-sub fd-dialog-share-sub-muted">
            {target.clientName}
            {target.scope === 'FOLDER' ? ` / ${target.label}` : ''}
          </p>

          <div className="fd-dialog-share-linkrow">
            <span className="fd-dialog-share-url">{created.url}</span>
            <button type="button" className="fd-dialog-share-copy" onClick={copy}>
              {copied ? 'Copied' : 'Copy link'}
            </button>
          </div>

          <div className="fd-dialog-share-actions">
            <button type="button" className="fd-dialog-btn" onClick={onClose}>
              Done
            </button>
          </div>
        </div>
      </div>
    );
  }

  // Form view (Figma 135:167).
  return (
    <div className="fd-overlay" role="presentation" onClick={e => { if (e.target === e.currentTarget && !mut.isPending) onClose(); }}>
      <div
        className="fd-dialog-share"
        role="dialog"
        aria-modal="true"
        aria-label="Create share link"
      >
        <h3>Create share link</h3>
        <p className="fd-dialog-share-sub">
          External access to {target.scope === 'FOLDER' ? 'a folder' : 'a document'} in{' '}
          {target.clientName}.
        </p>

        <div className="fd-dialog-share-context">{target.label}</div>

        <label className="fd-dialog-share-label" htmlFor="fd-share-access">
          Recipient permission
        </label>
        <select
          id="fd-share-access"
          ref={firstInputRef}
          className="fd-dialog-share-select"
          value={access}
          onChange={(e) => setAccess(e.target.value === 'VIEW' ? 'VIEW' : 'DOWNLOAD')}
        >
          <option value="DOWNLOAD">Download</option>
          <option value="VIEW">View only</option>
        </select>

        <label className="fd-dialog-share-label" htmlFor="fd-share-expiry">
          Link expires in
        </label>
        <select
          id="fd-share-expiry"
          className="fd-dialog-share-select"
          value={expiryDays}
          onChange={(e) => setExpiryDays(Number(e.target.value))}
        >
          <option value={0}>No expiry</option>
          <option value={1}>1 day</option>
          <option value={7}>7 days</option>
          <option value={30}>30 days</option>
          <option value={90}>90 days</option>
        </select>

        <label className="fd-dialog-share-label" htmlFor="fd-share-password">
          Password protection
        </label>
        <input
          id="fd-share-password"
          type="text"
          className="fd-dialog-share-input"
          placeholder="No password (optional)"
          value={password}
          onChange={(e) => setPassword(e.target.value)}
        />

        {mut.error ? (
          <p className="fd-dialog-share-error">{apiErrorDetail(mut.error)}</p>
        ) : null}

        <div className="fd-dialog-share-actions">
          <button type="button" className="fd-dialog-btn" onClick={onClose}>
            Cancel
          </button>
          <button
            type="button"
            className="fd-dialog-share-create"
            disabled={mut.isPending}
            onClick={() => mut.mutate()}
          >
            {mut.isPending ? 'Creating…' : 'Create link'}
          </button>
        </div>
      </div>
    </div>
  );
}
