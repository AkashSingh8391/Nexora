/**
 * Sprint 3 — in-app document preview workspace (Week 3 FR-05, PRD §7.4).
 *
 * Renders the actual document bytes for the supported types:
 *  - PDF  → native <iframe> (page nav, zoom, fit-to-page = the browser viewer)
 *  - DOCX and PPTX use sandboxed layout renderers.
 *  - XLSX → SheetJS → per-worksheet tabbed tables
 *  - JPEG/PNG → zoomable <img>
 *  - other → clear "unsupported" state + Download (if permitted)
 *
 * Right panel tabs: DETAILS / VERSIONS / ACTIVITY / SECURITY. No dummy data —
 * Security shows only the real retention fields (the seal/integrity system is
 * not implemented yet and is labeled as such, never invented).
 */
import { useEffect, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import OfficePreview from './OfficePreview';
import { useAuthStore } from '../auth/store';
import { Button, Badge } from '../../components/ui';
import { utcMsToZonedWallClock } from './timezones';
import {
  filesApi,
  type DocumentResponse,
  type DocumentPreviewMeta,
  type DocumentVersionResponse,
  type OcrExtractionResponse,
} from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import { docDisplayName } from './components/shared';

function fmtSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}
function fmtDate(iso: string | null | undefined): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleString(undefined, {
    day: '2-digit',
    month: 'short',
    year: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  });
}

/** The stored (absolute) expiry re-displayed in the IANA zone it was
 *  entered in — "1 Dec 2033, 10:25" style, or null/undefined-safe. */
function expiryInZone(iso: string | null | undefined, timeZone: string | null | undefined): string | null {
  if (!iso || !timeZone) return null;
  try {
    const wall = utcMsToZonedWallClock(Date.parse(iso), timeZone);
    return new Date(`${wall}:00Z`).toLocaleString(undefined, {
      day: '2-digit',
      month: 'short',
      year: 'numeric',
      hour: '2-digit',
      minute: '2-digit',
      timeZone: 'UTC',
    });
  } catch {
    return null;
  }
}
function extOf(name: string): string {
  return (name.split('.').pop() ?? '').toUpperCase();
}
function actionLabel(action: string): string {
  const map: Record<string, string> = {
    'document.uploaded': 'Uploaded',
    'document.downloaded': 'Downloaded',
    'document.previewed': 'Previewed',
    'document.renamed': 'Renamed',
    'document.moved': 'Moved',
    'document.duplicated': 'Duplicated',
    'document.deleted': 'Deleted',
    'document.restored': 'Restored',
    'document.version_restored': 'Version restored',
    'document.retention_set': 'Retention set',
    'document.retention_cleared': 'Retention lifted',
  };
  return map[action] ?? action.split('.').join(' ');
}

// ── Props ───────────────────────────────────────────────────────────────────

interface Props {
  cfId: string;
  doc: DocumentResponse;
  clientName: string;
  folderPath: string | null;
  onClose: () => void;
}

// ── Component ───────────────────────────────────────────────────────────────

export default function DocumentPreviewWorkspace({ cfId, doc: initialDoc, clientName, folderPath, onClose }: Props) {
  const [restored, setRestored] = useState<DocumentResponse | null>(null);
  const doc = restored?.id === initialDoc.id ? restored : initialDoc;
  const [downloadError, setDownloadError] = useState('');
  const qc = useQueryClient();
  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canPreview = hasPermission('client_file:preview');
  const canDownload = hasPermission('client_file:download');
  const canWrite = hasPermission('client_file:write');

  const [activeVersion, setActiveVersion] = useState<number>(doc.version);
  const [tab, setTab] = useState('details');
  const [sidebarOpen, setSidebarOpen] = useState(true);
  const [immersive, setImmersive] = useState(false);
  const workspaceRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const syncFullscreen = () => {
      if (!document.fullscreenElement) setImmersive(false);
    };
    document.addEventListener('fullscreenchange', syncFullscreen);
    return () => document.removeEventListener('fullscreenchange', syncFullscreen);
  }, []);

  async function toggleImmersive() {
    if (immersive) {
      setImmersive(false);
      if (document.fullscreenElement) await document.exitFullscreen().catch(() => undefined);
      return;
    }
    setImmersive(true);
    try {
      await workspaceRef.current?.requestFullscreen();
    } catch {
      // The in-app immersive layout still works when browser fullscreen is unavailable.
    }
  }

  const meta = useQuery({
    queryKey: ['preview-meta', cfId, doc.id],
    queryFn: () => filesApi.previewMeta(cfId, doc.id),
    enabled: canPreview,
  });

  async function downloadVersion(version: number, name: string) {
    setDownloadError('');
    try {
      if (version === doc.version) return await filesApi.download(cfId, doc.id, name);
      const blob = await filesApi.previewBlob(cfId, doc.id, version);
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = name;
      document.body.append(link);
      link.click();
      link.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 30000);
    } catch {
      setDownloadError('Could not download this version. Check your access or contact your firm administrator.');
    }
  }

  const versions = useQuery({
    queryKey: ['client-files', cfId, 'documents', doc.id, 'versions'],
    queryFn: () => filesApi.versions(cfId, doc.id),
  });

  const activity = useQuery({
    queryKey: ['document-activity', cfId, doc.id],
    queryFn: () => filesApi.documentActivity(cfId, doc.id),
  });

  // OCR extraction — polls while the capture pipeline is still working on this
  // document (status PENDING/PROCESSING), then stops once it reaches a
  // terminal state (COMPLETED/FAILED). Read-only: the endpoint only SELECTs
  // the pipeline's job + extraction-result rows, scoped to our tenant by RLS.
  const ocr = useQuery({
    queryKey: ['document-ocr', cfId, doc.id, activeVersion],
    queryFn: () => filesApi.ocrExtraction(cfId, doc.id),
    refetchInterval: (q) => {
      const s = q.state.data?.status;
      return s === 'COMPLETED' || s === 'FAILED' ? false : 5000;
    },
  });

  const restoreMut = useMutation({
    mutationFn: (v: number) => filesApi.restoreVersion(cfId, doc.id, v),
    onSuccess: (latest) => {
      setRestored(latest);
      setActiveVersion(latest.version);
      void meta.refetch();
      void qc.invalidateQueries({ queryKey: ['client-files'] });
    },
  });

  const pMeta: DocumentPreviewMeta | null = meta.data ?? null;

  return (
    <div ref={workspaceRef} className={`fixed inset-0 z-50 bg-slate-100 flex flex-col ${immersive ? 'fd-preview-immersive' : ''}`} role="dialog" aria-label={`Preview ${docDisplayName(doc.originalName)}`}>
      {/* ── HEADER ── */}
      {!immersive && <header className="flex items-center gap-3 px-4 py-2.5 bg-white border-b border-slate-200">
        <button type="button" className="fd-preview-icon-button" aria-label={sidebarOpen ? 'Collapse details sidebar' : 'Expand details sidebar'} title={sidebarOpen ? 'Collapse details sidebar' : 'Expand details sidebar'} onClick={() => setSidebarOpen((open) => !open)}>
          <PreviewIcon name={sidebarOpen ? 'panel-close' : 'panel-open'} />
        </button>
        <div className="min-w-0 flex-1">
          <div className="flex items-center gap-2">
            <span className="font-semibold text-slate-900 truncate max-w-[38vw]">{docDisplayName(doc.originalName)}</span>
            <Badge tone="default">{extOf(docDisplayName(doc.originalName)) || doc.mimeType?.split('/')[1]?.toUpperCase() || 'FILE'}</Badge>
            <span className="text-xs text-slate-500 whitespace-nowrap">{fmtSize(doc.sizeBytes)}</span>
          </div>
          <p className="text-xs text-slate-500 truncate">
            {clientName}
            {folderPath ? ` / ${folderPath}` : ''}
            {activeVersion !== doc.version ? ` · viewing v${activeVersion}` : ''}
          </p>
        </div>
        {canDownload && (
          <Button
            variant="secondary"
            size="sm"
            onClick={() => void downloadVersion(activeVersion, docDisplayName(doc.originalName))}
          >
            <PreviewIcon name="download" />
            Download
          </Button>
        )}
        <Button variant="secondary" size="sm" onClick={() => void toggleImmersive()}>
          <PreviewIcon name="fullscreen" />
          Full screen
        </Button>
        <Button variant="ghost" size="sm" onClick={onClose}>
          <PreviewIcon name="close" />
          Close
        </Button>
      </header>}
      {downloadError && <p className="bg-red-50 p-3 text-red-700" role="alert">{downloadError}</p>}

      <div className="flex-1 min-h-0 flex">
        {/* ── MAIN VIEWER ── */}
        <main className={`flex-1 min-w-0 overflow-auto ${immersive ? 'p-0' : 'p-4'}`}>
          {!immersive && <div className="fd-preview-document-title">
            <PreviewIcon name="file" />
            <span>{docDisplayName(doc.originalName)}</span>
            <Badge tone="default">{extOf(docDisplayName(doc.originalName)) || 'FILE'}</Badge>
          </div>}
          {immersive && <button type="button" className="fd-preview-exit-fullscreen" onClick={() => void toggleImmersive()} aria-label="Exit full screen">
            <PreviewIcon name="close" /> Exit full screen
          </button>}
          {meta.isPending && (
            <div className="h-full flex items-center justify-center text-sm text-slate-500">Loading preview…</div>
          )}
          {meta.error && (
            <div className="h-full flex flex-col items-center justify-center gap-3 text-sm">
              <p className="text-red-600">{apiErrorDetail(meta.error)}</p>
              <Button variant="secondary" size="sm" onClick={() => void meta.refetch()}>
                Retry
              </Button>
            </div>
          )}
          {pMeta && <Viewer key={doc.id + activeVersion} cfId={cfId} doc={doc} meta={pMeta} activeVersion={activeVersion} canDownload={canDownload} immersive={immersive} />}
        </main>

        {/* ── RIGHT INFO PANEL ── */}
        {!immersive && sidebarOpen && <aside className="fd-preview-sidebar w-96 shrink-0 bg-white border-l border-slate-200 overflow-y-auto">
          <div className="fd-preview-tabs" role="tablist" aria-label="File information">
            {([
              ['details', 'Details', 'details'],
              ['versions', 'Versions', 'versions'],
              ['ocr', 'Extracted text', 'ocr'],
              ['activity', 'Activity', 'activity'],
              ['security', 'Security', 'security'],
            ] as const).map(([id, label, icon]) => <button key={id} type="button" role="tab" aria-selected={tab === id} className={`fd-preview-tab ${tab === id ? 'is-active' : ''}`} onClick={() => setTab(id)}>
              <PreviewIcon name={icon} />{label}
            </button>)}
          </div>
          <div className="p-3 text-sm">
            {tab === 'details' && <DetailsTab uploader={pMeta?.uploadedByName ?? activity.data?.find(a => a.action === 'document.uploaded' && a.actorName)?.actorName} doc={doc} meta={pMeta} clientName={clientName} folderPath={folderPath} />}
            {tab === 'versions' && (
              <VersionsTab
                cfId={cfId}
                doc={doc}
                versions={versions.data ?? []}
                activeVersion={activeVersion}
                onSelectVersion={setActiveVersion}
                canPreview={canPreview}
                download={canDownload ? downloadVersion : undefined}
                canWrite={canWrite}
                restoreMut={restoreMut}
              />
            )}
            {tab === 'ocr' && <OcrTextTab data={ocr.data ?? null} pending={ocr.isPending} error={ocr.error} onRetry={() => void ocr.refetch()} />}
            {tab === 'activity' && <ActivityTab items={activity.data ?? []} pending={activity.isPending} error={activity.error} />}
            {tab === 'security' && <SecurityTab meta={pMeta} />}
          </div>
        </aside>}
      </div>
    </div>
  );
}

function PreviewIcon({ name }: { name: 'panel-close' | 'panel-open' | 'download' | 'fullscreen' | 'close' | 'file' | 'details' | 'versions' | 'ocr' | 'activity' | 'security' }) {
  const paths: Record<typeof name, string> = {
    'panel-close': 'M3 4h18v16H3z M8 4v16',
    'panel-open': 'M3 4h18v16H3z M16 4v16',
    download: 'M12 3v12m0 0 4-4m-4 4-4-4M4 20h16',
    fullscreen: 'M8 3H3v5m13-5h5v5M3 16v5h5m13-5v5h-5',
    close: 'M5 5l14 14M19 5 5 19',
    file: 'M6 3h8l5 5v13H6z M14 3v5h5 M9 13h7m-7 4h7',
    details: 'M12 16v-4m0-4h.01M22 12a10 10 0 1 1-20 0 10 10 0 0 1 20 0Z',
    versions: 'M3 12a9 9 0 1 0 3-6.7L3 8m0-5v5h5m4-1v6l4 2',
    ocr: 'M5 4h14M5 8h14M5 12h9M5 16h14M5 20h10',
    activity: 'M3 12h4l3-8 4 16 3-8h4',
    security: 'M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11Zm-3-11 2 2 4-4',
  };
  return <svg aria-hidden="true" className="fd-preview-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"><path d={paths[name]} /></svg>;
}

// ── MAIN viewer, format-specific ────────────────────────────────────────────

function Viewer({
  cfId,
  doc,
  meta,
  activeVersion,
  canDownload,
  immersive,
}: {
  cfId: string;
  doc: DocumentResponse;
  meta: DocumentPreviewMeta;
  activeVersion: number;
  canDownload: boolean;
  immersive: boolean;
}) {
  const versionParam = activeVersion === doc.version ? undefined : activeVersion;
  const [blobUrl, setBlobUrl] = useState<string | null>(null);
  const [office, setOffice] = useState<Blob | null>(null);
  const [zoom, setZoom] = useState(1);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const ref = useRef<{ url?: string; timer?: number }>({});

  useEffect(() => {
    setLoading(true);
    setLoadError(null);
    setBlobUrl(null);
    setOffice(null);

    let disposed = false;
    const run = async () => {
      try {
        switch (meta.previewType) {
          case 'pdf':
          case 'image':
          case 'video':
          case 'audio': {
            const blob = await filesApi.previewBlob(cfId, doc.id, versionParam);
            if (disposed) return;
            const url = URL.createObjectURL(blob);
            ref.current.url = url;
            setBlobUrl(url);
            break;
          }
          case 'docx':
          case 'xlsx':
          case 'pptx':
            setOffice(await filesApi.previewBlob(cfId, doc.id, versionParam));
            break;
          case 'unsupported':
            break;
        }
      } catch {
        setLoadError('Could not load this version. Check that the original file is available in storage.');
      } finally {
        setLoading(false);
      }
    };
    void run();
    return () => { disposed = true; };
  }, [cfId, doc.id, meta.previewType, versionParam]);

  useEffect(
    () => () => {
      if (ref.current.url) URL.revokeObjectURL(ref.current.url);
      if (ref.current.timer) clearTimeout(ref.current.timer);
    },
    []
  );

  if (loading) return <div className="h-full flex items-center justify-center text-sm text-slate-500">Loading preview…</div>;
  if (loadError)
    return (
      <div className="h-full flex flex-col items-center justify-center gap-3 text-sm">
        <p className="text-red-600">{loadError}</p>
        <Button variant="secondary" size="sm" onClick={() => location.reload()}>
          Retry
        </Button>
      </div>
    );

  switch (meta.previewType) {
    case 'pdf':
      return (
        <iframe src={blobUrl!} title={docDisplayName(doc.originalName)} className={`w-full ${immersive ? 'h-screen' : 'h-[calc(100vh-10rem)]'} rounded-md border border-slate-200 bg-white`} />
      );
    case 'image':
      return (
        <div className="h-full flex flex-col items-center gap-3">
          <div className="flex items-center gap-2">
            <Button variant="ghost" size="sm" onClick={() => setZoom((z) => Math.max(0.2, z - 0.25))}>
              −
            </Button>
            <span className="text-xs text-slate-500 w-14 text-center">{Math.round(zoom * 100)}%</span>
            <Button variant="ghost" size="sm" onClick={() => setZoom((z) => Math.min(4, z + 0.25))}>
              +
            </Button>
            <Button variant="ghost" size="sm" onClick={() => setZoom(1)}>
              Fit
            </Button>
          </div>
          <div className="overflow-auto max-w-full">
            <img
              src={blobUrl!}
              alt={docDisplayName(doc.originalName)}
              style={{ transform: `scale(${zoom})`, transformOrigin: 'top center' }}
              className="rounded-md"
            />
          </div>
        </div>
      );
    case 'video':
      return (
        <div className="h-full flex flex-col items-center gap-2">
          <video src={blobUrl!} controls className="w-full max-w-3xl rounded-md bg-black" />
          <p className="text-xs text-slate-500">{docDisplayName(doc.originalName)}</p>
        </div>
      );
    case 'audio':
      return (
        <div className="h-full flex flex-col items-center justify-center gap-3">
          <audio src={blobUrl!} controls className="w-full max-w-md" />
          <p className="text-xs text-slate-500">{docDisplayName(doc.originalName)}</p>
        </div>
      );
    case 'docx':
    case 'xlsx':
    case 'pptx':
      return office && <OfficePreview blob={office} kind={meta.previewType} fileName={docDisplayName(doc.originalName)} />;
    default:
      return (
        <div className="h-full flex flex-col items-center justify-center gap-3">
          <p className="text-sm text-slate-600">
            No in-app preview is available for this file type
            {doc.mimeType ? ` (${doc.mimeType})` : ''}.
          </p>
          {canDownload ? (
            <Button size="sm" onClick={() => void filesApi.download(cfId, doc.id, docDisplayName(doc.originalName)).catch(() => undefined)}>
              Download instead
            </Button>
          ) : (
            <p className="text-xs text-slate-400">You don't have download permission for this document.</p>
          )}
        </div>
      );
  }
}


function DetailsTab({
  uploader,
  doc,
  meta,
  clientName,
  folderPath,
}: {
  doc: DocumentResponse;
  meta: DocumentPreviewMeta | null;
  clientName: string;
  folderPath: string | null;
  uploader?: string | null;
}) {
  const rows: [string, string][] = [
    ['Original filename', docDisplayName(doc.originalName)],
    ['MIME type', doc.mimeType ?? '—'],
    ['File size', fmtSize(doc.sizeBytes)],
    ['Uploaded by', uploader || (doc.uploadedBy ? 'Team member' : 'System')],
    ['Upload date', fmtDate(doc.uploadedAt)],
    ['Client file', clientName],
    ['Folder', folderPath ?? '(root)'],
    ['SHA-256', doc.sha256 ? `${doc.sha256.slice(0, 16)}…` : '—'],
    ['Version', `v${doc.version}`],
    ['Storage', 'Firm document storage'],
  ];
  return (
    <dl className="space-y-2">
      {rows.map(([k, v]) => (
        <div key={k}>
          <dt className="text-xs text-slate-500">{k}</dt>
          <dd className="text-sm text-slate-800 break-words">{v}</dd>
        </div>
      ))}
      {meta?.retentionClass && <Badge tone="warning" className="mt-2">retention: {meta.retentionClass}</Badge>}
    </dl>
  );
}

// ── VERSIONS tab ────────────────────────────────────────────────────────────

type RestoreMutation = {
  isPending: boolean;
  error: unknown;
  mutate: (v: number) => void;
};

function VersionsTab({
  download,
  doc,
  versions,
  activeVersion,
  onSelectVersion,
  canPreview,
  canWrite,
  restoreMut,
}: {
  cfId: string;
  doc: DocumentResponse;
  download?: (version: number, name: string) => Promise<void>;
  versions: DocumentVersionResponse[];
  activeVersion: number;
  onSelectVersion: (v: number) => void;
  canPreview: boolean;
  canWrite: boolean;
  restoreMut: RestoreMutation;
}) {
  const [busy, setBusy] = useState(false);
  return (
    <ul className="space-y-3">
      {versions.length === 0 && <li className="text-sm text-slate-500">No versions recorded.</li>}
      {versions.map((v) => (
        <li key={v.version} className="rounded-md border border-slate-200 p-2.5">
          <div className="flex items-center justify-between gap-2">
            <div className="flex items-center gap-2">
              <Badge tone={v.version === doc.version ? 'success' : 'default'}>v{v.version}</Badge>
              <span className="text-xs text-slate-500">
                {fmtSize(v.sizeBytes)} · {fmtDate(v.uploadedAt)}
              </span>
            </div>
            <div className="flex gap-2">
              {v.version !== activeVersion && canPreview && (
                <button className="text-xs text-indigo-600 hover:underline" onClick={() => onSelectVersion(v.version)}>
                  View
                </button>
              )}
              {download && <button disabled={busy} className="text-xs text-slate-600 hover:underline"
                onClick={async () => {
                  setBusy(true);
                  try { await download(v.version, v.filename); } finally { setBusy(false); }
                }}>{busy ? 'Downloading...' : 'Download'}</button>}
              {canWrite && v.version < doc.version && (
                <button
                  className="text-xs text-slate-600 hover:underline disabled:opacity-50"
                  disabled={restoreMut.isPending}
                  onClick={() => restoreMut.mutate(v.version)}
                >
                  Restore
                </button>
              )}
            </div>
          </div>
          {v.changeNote && <p className="mt-1 text-xs text-slate-400">{v.changeNote}</p>}
        </li>
      ))}
      {restoreMut.error ? (
        <p className="text-xs text-red-600">{apiErrorDetail(restoreMut.error)}</p>
      ) : null}
    </ul>
  );
}

// ── ACTIVITY tab ────────────────────────────────────────────────────────────

function ActivityTab({
  items,
  pending,
  error,
}: {
  items: { action: string; actorName: string | null; occurredAt: string }[];
  pending: boolean;
  error: unknown;
}) {
  if (pending) return <p className="text-sm text-slate-500">Loading activity…</p>;
  if (error) return <p className="text-sm text-red-600">{apiErrorDetail(error)}</p>;
  if (items.length === 0) return <p className="text-sm text-slate-500">No recorded activity yet.</p>;
  return (
    <ul className="space-y-2">
      {items.map((a, i) => (
        <li key={i} className="text-sm">
          <span className="font-medium text-slate-800">{actionLabel(a.action)}</span>
          {a.actorName ? <span className="text-slate-500"> by {a.actorName}</span> : null}
          <div className="text-xs text-slate-400">{fmtDate(a.occurredAt)}</div>
        </li>
      ))}
    </ul>
  );
}

// ── EXTRACTED TEXT (OCR) tab ────────────────────────────────────────────────

function OcrStatusChip({ status }: { status: OcrExtractionResponse['status'] }) {
  const tone =
    status === 'COMPLETED' ? 'success' : status === 'FAILED' ? 'danger' : status === 'PROCESSING' ? 'warning' : 'default';
  const label =
    status === 'COMPLETED' ? 'OCR Completed' : status === 'FAILED' ? 'OCR Failed' : status === 'PROCESSING' ? 'OCR Processing…' : 'OCR Pending';
  return <Badge tone={tone}>{label}</Badge>;
}

function OcrTextTab({
  data,
  pending,
  error,
  onRetry,
}: {
  data: OcrExtractionResponse | null;
  pending: boolean;
  error: unknown;
  onRetry: () => void;
}) {
  if (pending && !data) return <p className="text-sm text-slate-500">Loading OCR status…</p>;
  if (error)
    return (
      <div className="space-y-2">
        <p className="text-sm text-red-600">{apiErrorDetail(error)}</p>
        <Button variant="secondary" size="sm" onClick={onRetry}>Retry</Button>
      </div>
    );
  if (!data) return <p className="text-sm text-slate-500">No OCR data.</p>;

  return (
    <div className="space-y-3">
      <div className="flex items-center gap-2">
        <OcrStatusChip status={data.status} />
        {data.status === 'COMPLETED' && data.ocrStatus === 'PARTIAL' ? (
          <span className="text-xs text-amber-600">({data.failedPages ?? 0}/{data.totalPages ?? '–'} pages failed)</span>
        ) : null}
      </div>

      {data.status === 'FAILED' && data.lastError ? (
        <p className="text-xs text-red-600">{data.lastError}</p>
      ) : null}

      {data.status === 'COMPLETED' ? (
        <>
          <dl className="grid grid-cols-2 gap-2 text-xs text-slate-500">
            <div><dt>Total pages</dt><dd className="text-sm text-slate-800">{data.totalPages ?? '—'}</dd></div>
            <div><dt>Avg confidence</dt><dd className="text-sm text-slate-800">{data.avgConfidence != null ? `${Math.round(data.avgConfidence * 100)}%` : '—'}</dd></div>
          </dl>
          {data.methodCounts && Object.keys(data.methodCounts).length > 0 ? (
            <div className="flex flex-wrap gap-1">
              {Object.entries(data.methodCounts).map(([m, n]) => (
                <Badge key={m} tone="default">{m} ×{n}</Badge>
              ))}
            </div>
          ) : null}
          {data.pages && data.pages.length > 0 ? (
            <details className="text-xs text-slate-500">
              <summary className="cursor-pointer hover:text-slate-700">Per-page breakdown ({data.pages.length} pages)</summary>
              <ul className="mt-1 space-y-1">
                {data.pages.map((p) => (
                  <li key={p.page} className="rounded-md border border-slate-200 p-1.5">
                    <div className="flex items-center justify-between">
                      <span className="font-medium text-slate-700">Page {p.page}</span>
                      <span className="text-slate-400">{p.method}{p.confidence != null ? ` · ${Math.round(p.confidence * 100)}%` : ''}</span>
                    </div>
                    {p.error ? <p className="text-red-600">{p.error}</p> : null}
                    {p.text ? <p className="mt-0.5 whitespace-pre-wrap text-slate-600">{p.text}</p> : null}
                  </li>
                ))}
              </ul>
            </details>
          ) : null}
          <div>
            <div className="text-xs text-slate-500 mb-1">Extracted text</div>
            <pre className="max-h-80 overflow-auto rounded-md border border-slate-200 bg-slate-50 p-2 text-xs text-slate-700 whitespace-pre-wrap">
              {data.combinedText || 'No extracted text.'}
            </pre>
          </div>
        </>
      ) : null}

      {data.status === 'PROCESSING' || data.status === 'PENDING' ? (
        <p className="text-xs text-slate-500">
          {data.enqueuedAt ? `Queued ${fmtDate(data.enqueuedAt)}. ` : ''}OCR is running on the capture pipeline — this panel updates automatically.
        </p>
      ) : null}
    </div>
  );
}

// ── SECURITY tab ────────────────────────────────────────────────────────────

function SecurityTab({ meta }: { meta: DocumentPreviewMeta | null }) {
  if (!meta) return <p className="text-sm text-slate-500">Loading…</p>;
  const underRetention = meta.retentionUntil != null && new Date(meta.retentionUntil).getTime() > Date.now();
  return (
    <dl className="space-y-2">
      <div>
        <dt className="text-xs text-slate-500">Document seal / integrity</dt>
        <dd className="text-sm text-slate-700">
          <Badge tone="warning">Not implemented</Badge>{' '}
          <span className="text-xs text-slate-400">integrity sealing is not in Sprint 3 — not shown as a status</span>
        </dd>
      </div>
      <div>
        <dt className="text-xs text-slate-500">Retention policy</dt>
        <dd className="text-sm text-slate-800">
          {meta.retentionClass ? (
            <Badge tone={underRetention ? 'warning' : 'default'}>{meta.retentionClass}</Badge>
          ) : (
            <span className="text-slate-500">None</span>
          )}
        </dd>
      </div>
      <div>
        <dt className="text-xs text-slate-500">Retention expiry</dt>
        <dd className="text-sm text-slate-800">
          {meta.retentionUntil ? fmtDate(meta.retentionUntil) : '—'}
          {meta.retentionTimezone ? (
            <span className="ml-2 text-xs text-slate-500">
              ({expiryInZone(meta.retentionUntil, meta.retentionTimezone)}, {meta.retentionTimezone})
            </span>
          ) : null}
          {underRetention ? <span className="ml-2 text-xs text-amber-600">deletion refused until this date</span> : null}
        </dd>
      </div>
      <div>
        <dt className="text-xs text-slate-500">Legal hold</dt>
        <dd className="text-sm text-slate-800">
          {meta.retentionClass?.toUpperCase().includes('LEGAL') ? (
            <Badge tone="danger">Legal hold active</Badge>
          ) : (
            <span className="text-slate-500">None</span>
          )}
        </dd>
      </div>
      <p className="text-xs text-slate-400">
        Access is gated on the caller's role permission + object-level grant, enforced server-side.
      </p>
    </dl>
  );
}
