// ── Share links ─────────────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useEffect, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Button, Badge, Modal, Input, Toggle } from '../../../components/ui';
import { filesApi, type ShareLinkResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';
import { fmtDate, docDisplayName } from './shared';

export function ShareLinksModal({
  cfId,
  open,
  onClose,
  /** Drive v2: open pre-configured to share this specific document. */
  presetDocId,
  /** Drive v2: open pre-configured to share this specific FOLDER. */
  presetFolderId,
}: {
  cfId: string;
  open: boolean;
  onClose: () => void;
  presetDocId?: string;
  presetFolderId?: string;
}) {
  const qc = useQueryClient();
  const links = useQuery({
    queryKey: ['client-files', cfId, 'share-links'],
    queryFn: () => filesApi.shareLinks(cfId),
    enabled: open,
  });
  // ── Per-item share history (§10 v2) ────────────────────────────────────────
  // Each document / folder has its OWN history: this modal shows only the
  // links generated for the preset target (the row the user opened it from).
  // The combined firm-wide history (every link across every client file) now
  // lives on the Shared Links sidebar page, not here. No preset (shouldn't
  // happen after the landing button routes to /shared-links) = the whole
  // client file's links, as a safe fallback.
  const itemLinks = useMemo(() => {
    const all = links.data ?? [];
    if (presetFolderId) return all.filter((l) => l.scope === 'FOLDER' && l.folderId === presetFolderId);
    if (presetDocId) return all.filter((l) => l.documentId === presetDocId);
    return all;
  }, [links.data, presetFolderId, presetDocId]);
  const [expanded, setExpanded] = useState<ShareLinkResponse | null>(null);
  const accessLogs = useQuery({
    queryKey: ['share-links', expanded?.id, 'logs'],
    queryFn: () => (expanded ? filesApi.shareLinkAccessLogs(cfId, expanded.id) : Promise.resolve([])),
    enabled: !!expanded,
  });

  const [creating, setCreating] = useState(false);
  const [access, setAccess] = useState<'DOWNLOAD' | 'VIEW'>('DOWNLOAD');
  const [maxDl, setMaxDl] = useState('');
  const [password, setPassword] = useState('');
  const [expiryDays, setExpiryDays] = useState('');
  // ── Drive v2 (V28): FOLDER scope (share a folder's documents) + watermark ──
  const shareFolders = useQuery({
    queryKey: ['client-files', cfId, 'folders'],
    queryFn: () => filesApi.folders(cfId),
    enabled: creating,
  });
  const [scope, setScope] = useState<'DOCUMENT' | 'FOLDER'>('DOCUMENT');
  const [shareFolderId, setShareFolderId] = useState('');
  /** Drive v2 (V28): a SPECIFIC document to share (backend documentId). ''
   *  = the client file's latest document (legacy default). */
  const [shareDocumentId, setShareDocumentId] = useState(presetDocId ?? '');
  // A per-row / per-folder "Share" preselects its target when the modal opens.
  useEffect(() => {
    if (!open) return;
    if (presetFolderId) {
      setScope('FOLDER');
      setShareFolderId(presetFolderId);
      setShareDocumentId('');
    } else if (presetDocId) {
      setScope('DOCUMENT');
      setShareDocumentId(presetDocId);
      setShareFolderId('');
    }
  }, [open, presetDocId, presetFolderId]);
  const [watermark, setWatermark] = useState<'inherit' | 'on' | 'off'>('inherit');
  // Documents available to target when scope=DOCUMENT (specific-file share).
  const shareDocs = useQuery({
    queryKey: ['client-files', cfId, 'documents'],
    queryFn: () => filesApi.documents(cfId),
    enabled: creating,
  });
  const createMut = useMutation({
    mutationFn: () =>
      filesApi.createShareLink(cfId, {
        access,
        maxDownloads: maxDl ? Number(maxDl) : null,
        password: password || undefined,
        expiresAt: expiryDays ? new Date(Date.now() + Number(expiryDays) * 86_400_000).toISOString() : null,
        // Drive v2: FOLDER scope needs a target folder; DOCUMENT scope can
        // target a specific document (documentId) or fall back to the latest.
        scope,
        folderId: scope === 'FOLDER' ? (shareFolderId || null) : null,
        documentId: scope === 'DOCUMENT' ? (shareDocumentId || null) : null,
        watermark: watermark === 'inherit' ? null : watermark === 'on',
      }),
    onSuccess: () => {
      setCreating(false);
      setPassword('');
      setShareDocumentId('');
      qc.invalidateQueries({ queryKey: ['client-files', cfId, 'share-links'] });
    },
  });

  const revokeMut = useMutation({
    mutationFn: (id: string) => filesApi.revokeShareLink(cfId, id),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['client-files', cfId, 'share-links'] }),
  });

  return (
    <Modal
      open={open}
      onClose={onClose}
      title={
        <>
          {presetFolderId ? 'Folder share links' : 'Document share links'}
          {links.data ? <span className="ml-2 text-sm font-normal text-slate-500">{itemLinks.length}</span> : null}
        </>
      }
      footer={
        <>
          <Button variant="ghost" onClick={() => setCreating((v) => !v)}>
            {creating ? 'Hide form' : 'New share link'}
          </Button>
          <Button onClick={onClose}>Close</Button>
        </>
      }
    >
      {creating && (
        <div className="mb-4 rounded-md border border-slate-200 p-3 space-y-2">
          <div className="flex gap-4">
            <Toggle checked={access === 'VIEW'} onChange={() => setAccess((a) => (a === 'VIEW' ? 'DOWNLOAD' : 'VIEW'))} label="View only" />
            <Input value={maxDl} onChange={(e) => setMaxDl(e.target.value)} placeholder="Max downloads (blank = ∞)" className="w-44" />
          </div>
          <div className="flex gap-4">
            <Input value={password} onChange={(e) => setPassword(e.target.value)} placeholder="Password (optional)" type="password" className="w-56" />
            <Input value={expiryDays} onChange={(e) => setExpiryDays(e.target.value)} placeholder="Expires in days (blank = firm ceiling)" className="w-56" />
          </div>
          {/* Drive v2: share scope + watermark override. */}
          <div className="flex flex-wrap gap-4 items-center">
            <Toggle
              checked={scope === 'FOLDER'}
              onChange={() => setScope((s) => (s === 'FOLDER' ? 'DOCUMENT' : 'FOLDER'))}
              label="Share a whole folder"
            />
            {scope === 'FOLDER' ? (
              <select
                aria-label="Folder to share"
                className="w-56 rounded-md border border-slate-300 px-2 py-1.5 text-sm"
                value={shareFolderId}
                onChange={(e) => setShareFolderId(e.target.value)}
              >
                <option value="">Choose a folder…</option>
                {(shareFolders.data ?? []).map((f) => (
                  <option key={f.id} value={f.id}>
                    {f.path}
                  </option>
                ))}
              </select>
            ) : (
              /* DOCUMENT scope: target a SPECIFIC file, or the client file's
               * latest document when "Latest" is chosen. */
              <select
                aria-label="Document to share"
                className="w-64 rounded-md border border-slate-300 px-2 py-1.5 text-sm"
                value={shareDocumentId}
                onChange={(e) => setShareDocumentId(e.target.value)}
              >
                <option value="">Latest document</option>
                {(shareDocs.data ?? [])
                  .filter((d) => !d.deletedAt)
                  .map((d) => (
                    <option key={d.id} value={d.id}>
                      {docDisplayName(d.originalName)}
                      {d.version > 1 ? ` (v${d.version})` : ''}
                    </option>
                  ))}
              </select>
            )}
            <label className="flex items-center gap-2 text-sm text-slate-600">
              Watermark
              <select
                aria-label="Watermark override"
                className="rounded-md border border-slate-300 px-2 py-1 text-xs"
                value={watermark}
                onChange={(e) => setWatermark(e.target.value === 'on' || e.target.value === 'off' ? e.target.value : 'inherit')}
              >
                <option value="inherit">Inherit firm setting</option>
                <option value="on">On</option>
                <option value="off">Off</option>
              </select>
            </label>
          </div>
          <div className="flex justify-end">
            <Button
              size="sm"
              loading={createMut.isPending}
              disabled={scope === 'FOLDER' && !shareFolderId}
              onClick={() => createMut.mutate()}
            >
              Create link
            </Button>
          </div>
          {createMut.error ? <p className="text-xs text-red-600">{apiErrorDetail(createMut.error)}</p> : null}
        </div>
      )}

      {itemLinks.length === 0 && !creating ? (
        <p className="text-sm text-slate-500">
          {presetFolderId ? 'No share links for this folder yet.' : 'No share links for this document yet.'}
        </p>
      ) : null}
      {revokeMut.error ? (
        <p className="text-xs text-red-600">
          Could not revoke the share link — {apiErrorDetail(revokeMut.error)}
        </p>
      ) : null}
      {/* Max ~4 visible; more scroll inside the modal (row ≈ 76px + 8px
          gap → ~330px fits four). Only THIS document's / folder's links —
          the combined firm-wide history now lives on the Shared Links page. */}
      <ul className="space-y-2 max-h-[330px] overflow-y-auto pr-1">
        {itemLinks.map((l) => (
          <li key={l.id} className="rounded-md border border-slate-200 p-3 text-sm">
            <div className="flex items-center justify-between gap-3">
              <span className="font-mono text-xs break-all">{l.url}</span>
              <div className="flex gap-2 shrink-0">
                <Badge tone={l.revoked ? 'danger' : 'success'}>{l.revoked ? 'Revoked' : l.access}</Badge>
                {l.scope === 'FOLDER' && <Badge tone="info">folder</Badge>}
                {l.hasPassword && <Badge tone="warning">password</Badge>}
                {l.watermark === true && <Badge tone="warning">watermark</Badge>}
                {l.maxDownloads != null && <Badge>{l.downloadCount}/{l.maxDownloads} dl</Badge>}
              </div>
            </div>
            <div className="mt-2 flex gap-3 text-xs">
              <button className="text-slate-500 hover:underline" onClick={() => setExpanded(l)}>
                Access log
              </button>
              {!l.revoked && (
                <button className="text-red-600 hover:underline" onClick={() => revokeMut.mutate(l.id)}>
                  Revoke
                </button>
              )}
            </div>
          </li>
        ))}
      </ul>

      {expanded && (
        <div className="mt-3">
          <p className="text-xs font-semibold uppercase tracking-wide text-slate-500 mb-1">
            Access log — {expanded.token}
          </p>
          {accessLogs.data?.length === 0 ? (
            <p className="text-sm text-slate-500">No recorded access yet.</p>
          ) : (
            <table className="w-full text-xs">
              <tbody>
                {(accessLogs.data ?? []).map((a) => (
                  <tr key={a.id} className="border-t border-slate-100">
                    <td className="py-1 pr-2">{fmtDate(a.accessedAt)}</td>
                    <td className="pr-2">{a.accessKind}</td>
                    <td className="pr-2">{a.isPreviewBot ? 'preview bot' : 'external visitor'}</td>
                    <td>dl {a.downloadCount}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}
    </Modal>
  );
}
