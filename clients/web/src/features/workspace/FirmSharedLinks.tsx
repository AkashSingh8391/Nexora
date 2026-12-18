import { useMemo, useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQueries, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import {
  filesApi,
  type ShareLinkResponse,
  type ShareLinkAccessLog,
} from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import { docDisplayName } from '../files/components/shared';
import { Button, Badge, Input, Toggle, Modal } from '../../components/ui';
import { useToast } from '../../components/ui';
import { Art } from '../onboarding/Onboarding';
import './firm-dashboard.css';

function fmtDate(iso: string | null | undefined): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleDateString('en-GB', { day: '2-digit', month: 'short', year: 'numeric' });
}

/**
 * Firm-level Shared Links page — the single combined history of every share
 * link across the firm's client files.
 *
 * §10 v2 split: per-document and per-folder share histories now show ONLY
 * that item's links (the drive's share dialog filters to the preset target).
 * The combined history moved here, retaining its full existing functionality:
 *   - create a new link (client file → document / folder, access permission,
 *     expiry, password, max downloads, watermark),
 *   - view / copy the generated URL,
 *   - per-link access logs,
 *   - revoke a link.
 *
 * Backend endpoints reused (no API changes): the per-client-file share-link
 * list / create / revoke / access-logs, aggregated client-file-by-client-file.
 *
 * [preview] (design-system mirror) renders the empty-state card only, no API
 * calls — same contract as [FirmRecycleBin]'s preview.
 */
export function FirmSharedLinks({ preview = false }: { preview?: boolean }) {
  const qc = useQueryClient();
  const toast = useToast();
  const can = useAuthStore((s) => s.hasPermission);
  const canCreate = can('share_link:create');
  const canManage = can('share_link:manage');

  const cfs = useQuery({
    queryKey: ['client-files'],
    queryFn: () => filesApi.clientFiles(),
    enabled: !preview,
    staleTime: 60_000,
  });
  const cfList = cfs.data ?? [];

  // Every client file's share links, aggregated into one combined list.
  const linkQueries = useQueries({
    queries: cfList.map((cf) => ({
      queryKey: ['client-files', cf.id, 'share-links'],
      queryFn: () => filesApi.shareLinks(cf.id),
      enabled: !preview,
    })),
  });
  // useQueries results can lag cfList by a render (a new client file just
  // appeared / one was archived) — drop rows whose client file no longer
  // matches the query at that index so a stale pairing can't crash the render.
  const allLinks = useMemo(
    () =>
      linkQueries.flatMap((q, i) => {
        const cf = cfList[i];
        return cf ? (q.data ?? []).map((l) => ({ link: l, clientFile: cf })) : [];
      }),
    [linkQueries, cfList]
  );
  const anyLinksLoading = linkQueries.some((q) => q.isLoading);
  const sorted = useMemo(
    () =>
      [...allLinks].sort(
        (a, b) => new Date(b.link.createdAt).getTime() - new Date(a.link.createdAt).getTime()
      ),
    [allLinks]
  );

  // ── Create form (mirrors the drive share-dialog, with a client-file picker) ──
  const [creating, setCreating] = useState(false);
  const [createCfId, setCreateCfId] = useState('');
  const [scope, setScope] = useState<'DOCUMENT' | 'FOLDER'>('DOCUMENT');
  const [targetDoc, setTargetDoc] = useState('');
  const [targetFolder, setTargetFolder] = useState('');
  const [access, setAccess] = useState<'DOWNLOAD' | 'VIEW'>('DOWNLOAD');
  const [maxDl, setMaxDl] = useState('');
  const [password, setPassword] = useState('');
  const [expiryDays, setExpiryDays] = useState('');
  const [watermark, setWatermark] = useState<'inherit' | 'on' | 'off'>('inherit');
  const [created, setCreated] = useState<ShareLinkResponse | null>(null);

  const createDocs = useQuery({
    queryKey: ['client-files', createCfId, 'documents'],
    queryFn: () => filesApi.documents(createCfId),
    enabled: creating && !!createCfId,
  });
  const createFolders = useQuery({
    queryKey: ['client-files', createCfId, 'folders'],
    queryFn: () => filesApi.folders(createCfId),
    enabled: creating && !!createCfId,
  });

  const createMut = useMutation({
    mutationFn: () =>
      filesApi.createShareLink(createCfId, {
        access,
        maxDownloads: maxDl ? Number(maxDl) : null,
        password: password || undefined,
        expiresAt: expiryDays ? new Date(Date.now() + Number(expiryDays) * 86_400_000).toISOString() : null,
        scope,
        folderId: scope === 'FOLDER' ? (targetFolder || null) : null,
        documentId: scope === 'DOCUMENT' ? (targetDoc || null) : null,
        watermark: watermark === 'inherit' ? null : watermark === 'on',
      }),
    onSuccess: (l) => {
      setCreated(l);
      setCreating(false);
      resetCreate();
      qc.invalidateQueries({ queryKey: ['client-files', l.clientFileId, 'share-links'] });
    },
  });

  function resetCreate() {
    setCreateCfId('');
    setScope('DOCUMENT');
    setTargetDoc('');
    setTargetFolder('');
    setAccess('DOWNLOAD');
    setMaxDl('');
    setPassword('');
    setExpiryDays('');
    setWatermark('inherit');
  }

  // ── Per-row access log + copy + revoke ──────────────────────────────────────
  const [logFor, setLogFor] = useState<{ cfId: string; link: ShareLinkResponse } | null>(null);
  const accessLogs = useQuery({
    queryKey: ['share-links', logFor?.link.id, 'logs'],
    queryFn: () => (logFor ? filesApi.shareLinkAccessLogs(logFor.cfId, logFor.link.id) : Promise.resolve([] as ShareLinkAccessLog[])),
    enabled: !!logFor,
  });
  const [copiedId, setCopiedId] = useState<string | null>(null);
  async function copyUrl(l: ShareLinkResponse) {
    try {
      await navigator.clipboard.writeText(l.url);
      setCopiedId(l.id);
      setTimeout(() => setCopiedId((c) => (c === l.id ? null : c)), 1_500);
    } catch {
      toast.push('error', 'Could not copy the link to the clipboard.');
    }
  }
  const revokeMut = useMutation({
    mutationFn: (l: ShareLinkResponse) => filesApi.revokeShareLink(l.clientFileId, l.id),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: ['client-files'] });
      toast.push('success', 'Share link revoked.');
    },
    onError: (e: unknown) => toast.push('error', apiErrorDetail(e)),
  });

  // ── Preview: the inert empty-state card, no API calls (Figma 237:3303). ────
  if (preview) {
    return (
      <div className="fd">
        <div className="fd-page-head">
          <div>
            <h1>Shared Links</h1>
            <p>Links to files you share with clients and others.</p>
          </div>
        </div>
        <div className="fd-listcard">
          <div className="fd-listcard-text">
            <h3>
              <span className="fd-file-icon" aria-hidden="true">
                <Art name="link.svg" />
              </span>
              No shared links yet
            </h3>
            <p>Links you create to share a file securely will appear here with their expiry and download counts.</p>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="fd">
      {/* Recycle-bin-style back pill so the page reads as part of Smart Drive. */}
      <div className="fd-rb-backrow">
        <Link to="/files" className="fd-rb-backpill">
          ←&nbsp;&nbsp;Smart Drive
        </Link>
      </div>

      <div className="fd-page-head">
        <div>
          <h1>Shared Links</h1>
          <p>Every link your firm has shared, across all client files.</p>
        </div>
        <div className="fd-head-actions">
          {canCreate && (
            <Button variant="secondary" onClick={() => setCreating((v) => !v)}>
              {creating ? 'Hide form' : 'New share link'}
            </Button>
          )}
        </div>
      </div>

      {created && (
        <div className="mb-4 flex items-center justify-between gap-3 rounded-md border border-emerald-200 bg-emerald-50 p-3 text-sm">
          <div className="min-w-0">
            <p className="font-medium text-emerald-800">Share link created</p>
            <p className="truncate font-mono text-xs text-emerald-700">{created.url}</p>
          </div>
          <Button size="sm" onClick={() => copyUrl(created)}>
            {copiedId === created.id ? 'Copied' : 'Copy link'}
          </Button>
        </div>
      )}

      {creating && (
        <div className="mb-4 space-y-2 rounded-md border border-slate-200 bg-white p-3 text-sm">
          <div className="flex flex-wrap items-center gap-4">
            <select
              aria-label="Client file to share"
              className="w-64 rounded-md border border-slate-300 px-2 py-1.5 text-sm"
              value={createCfId}
              onChange={(e) => {
                setCreateCfId(e.target.value);
                setTargetDoc('');
                setTargetFolder('');
              }}
            >
              <option value="">Choose a client file…</option>
              {cfList.map((cf) => (
                <option key={cf.id} value={cf.id}>
                  {cf.name}
                </option>
              ))}
            </select>
            <Toggle
              checked={scope === 'FOLDER'}
              onChange={() => setScope((s) => (s === 'FOLDER' ? 'DOCUMENT' : 'FOLDER'))}
              label="Share a whole folder"
            />
            <Toggle
              checked={access === 'VIEW'}
              onChange={() => setAccess((a) => (a === 'VIEW' ? 'DOWNLOAD' : 'VIEW'))}
              label="View only"
            />
          </div>
          {scope === 'FOLDER' ? (
            <select
              aria-label="Folder to share"
              className="w-64 rounded-md border border-slate-300 px-2 py-1.5 text-sm"
              value={targetFolder}
              onChange={(e) => setTargetFolder(e.target.value)}
            >
              <option value="">Choose a folder…</option>
              {(createFolders.data ?? []).map((f) => (
                <option key={f.id} value={f.id}>
                  {f.path}
                </option>
              ))}
            </select>
          ) : (
            <select
              aria-label="Document to share"
              className="w-64 rounded-md border border-slate-300 px-2 py-1.5 text-sm"
              value={targetDoc}
              onChange={(e) => setTargetDoc(e.target.value)}
            >
              <option value="">Latest document</option>
              {(createDocs.data ?? [])
                .filter((d) => !d.deletedAt)
                .map((d) => (
                  <option key={d.id} value={d.id}>
                    {docDisplayName(d.originalName)}
                    {d.version > 1 ? ` (v${d.version})` : ''}
                  </option>
                ))}
            </select>
          )}
          <div className="flex flex-wrap gap-4">
            <Input value={maxDl} onChange={(e) => setMaxDl(e.target.value)} placeholder="Max downloads (blank = ∞)" className="w-44" />
            <Input value={password} onChange={(e) => setPassword(e.target.value)} placeholder="Password (optional)" type="password" className="w-52" />
            <Input value={expiryDays} onChange={(e) => setExpiryDays(e.target.value)} placeholder="Expires in days (blank = firm ceiling)" className="w-56" />
            <label className="flex items-center gap-2 text-slate-600">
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
          <div className="flex items-center justify-end">
            <Button
              size="sm"
              loading={createMut.isPending}
              disabled={!createCfId || (scope === 'FOLDER' && !targetFolder)}
              onClick={() => createMut.mutate()}
            >
              Create link
            </Button>
          </div>
          {createMut.error ? <p className="text-xs text-red-600">{apiErrorDetail(createMut.error)}</p> : null}
        </div>
      )}

      {anyLinksLoading ? (
        <p className="text-sm text-slate-500">Loading shared links…</p>
      ) : sorted.length === 0 ? (
        <div className="fd-listcard">
          <div className="fd-listcard-text">
            <h3>
              <span className="fd-file-icon" aria-hidden="true">
                <Art name="link.svg" />
              </span>
              No shared links yet
            </h3>
            <p>Links you create to share a file securely will appear here with their expiry and download counts.</p>
          </div>
        </div>
      ) : (
        <ul className="space-y-2">
          {sorted.map(({ link: l, clientFile: cf }) => (
            <li key={l.id} className="rounded-md border border-slate-200 bg-white p-3 text-sm">
              <div className="flex items-center justify-between gap-3">
                <div className="min-w-0">
                  <p className="truncate font-medium text-slate-800">{cf.name}</p>
                  <span className="font-mono text-xs break-all text-slate-500">{l.url}</span>
                </div>
                <div className="flex gap-2 shrink-0">
                  <Badge tone={l.revoked ? 'danger' : 'success'}>{l.revoked ? 'Revoked' : l.access}</Badge>
                  {l.scope === 'FOLDER' && <Badge tone="info">folder</Badge>}
                  {l.hasPassword && <Badge tone="warning">password</Badge>}
                  {l.watermark === true && <Badge tone="warning">watermark</Badge>}
                  {l.maxDownloads != null && <Badge>{l.downloadCount}/{l.maxDownloads} dl</Badge>}
                </div>
              </div>
              <div className="mt-2 flex flex-wrap items-center gap-3 text-xs text-slate-500">
                <span>Created {fmtDate(l.createdAt)}</span>
                <span>Expires {l.expiresAt ? fmtDate(l.expiresAt) : 'never'}</span>
                <div className="ml-auto flex gap-3">
                  <button className="text-slate-600 hover:underline" onClick={() => copyUrl(l)}>
                    {copiedId === l.id ? 'Copied' : 'Copy link'}
                  </button>
                  {canManage && (
                    <button className="text-slate-600 hover:underline" onClick={() => setLogFor({ cfId: l.clientFileId, link: l })}>
                      Access log
                    </button>
                  )}
                  {canManage && !l.revoked && (
                    <button
                      className="text-red-600 hover:underline"
                      disabled={revokeMut.isPending}
                      onClick={() => revokeMut.mutate(l)}
                    >
                      Revoke
                    </button>
                  )}
                </div>
              </div>
            </li>
          ))}
        </ul>
      )}

      {logFor && (
        <Modal open title="Access log" onClose={() => setLogFor(null)}>
          <div className="overflow-x-auto">
          {accessLogs.isPending ? <p role="status">Loading access history...</p>
          : accessLogs.isError ? <p role="alert">Unable to load access history. <button onClick={() => void accessLogs.refetch()}>Retry</button></p>
          : accessLogs.data?.length === 0 ? (
            <p className="text-sm text-slate-500">No recorded access yet.</p>
          ) : (
            <table className="w-full text-left text-sm">
              <thead><tr><th>Date</th><th>Action</th><th>Visitor</th><th>Downloads</th></tr></thead>
              <tbody>
                {(accessLogs.data ?? []).map((a) => (
                  <tr key={a.id} className="border-t border-slate-100">
                    <td className="py-1 pr-2">{fmtDate(a.accessedAt)}</td>
                    <td className="pr-2">{a.accessKind}</td>
                    <td className="pr-2">{a.isPreviewBot ? 'preview bot' : 'external visitor'}</td>
                    <td>{a.downloadCount}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          </div>
        </Modal>
      )}
    </div>
  );
}
