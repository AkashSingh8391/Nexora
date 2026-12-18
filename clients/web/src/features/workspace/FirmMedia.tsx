import { useEffect, useMemo, useRef, useState } from 'react';
import { useUploadBatch, uploadProblem } from '../files/useUploadBatch';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { filesApi, type DocumentResponse, type MediaDocument } from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import { Art } from '../onboarding/Onboarding';
import SelectFilesModal from './SelectFilesModal';
import DocumentPreviewWorkspace from '../files/DocumentPreviewWorkspace';
import FolderDestinationBrowser, { type DestDocRef, type FolderDest } from '../files/FolderDestinationBrowser';
import { DocRowMenu } from '../files/components/DocRowMenu';
import { ConfirmRecycleModal } from '../files/components/ConfirmRecycleModal';
import { VersionsModal } from '../files/components/VersionsModal';
import { RenameModal } from '../files/components/RenameModal';
import { RetentionModal } from '../files/components/RetentionModal';
import { CreateShareLinkModal } from '../files/components/CreateShareLinkModal';
import type { DocRow } from '../files/components/shared';
import { docDisplayName } from '../files/components/shared';
import './firm-dashboard.css';

/**
 * Figma "Smart Drive and media" layer (356:681 / 356:1410 / 356:2119) —
 * the media trio (Videos, Photos / Images, Audio) on the shared workspace
 * shell: "Smart Drive / Media" breadcrumb + 36px title + subtitle, a
 * view-toggle chip row (List / Small grid / Large grid, + Filter / Sort on
 * Videos), then the content — Videos as a 3-up thumbnail card grid
 * (310×164 pastel tiles with a play mark), Photos / Audio as file rows
 * (white 95px cards, r12) with a purple "Open preview" / lavender
 * "Upload …" action on the right.
 *
 * Data + upload are the real backend surface: the CTA opens the shared
 * "Select files" modal with a type-specific picker + an "Upload to"
 * destination picker, and persists into the chosen client file + folder
 * over the SAME upload API the Firm Dashboard and Smart Drive use
 * (POST /client-files/{id}/upload → Wasabi + files/file_versions rows).
 * The firm-wide listing (GET /media/{type}) is fetched on load, so
 * uploaded media survive a refresh; each row deep-links into Smart Drive's
 * in-app preview (DocumentPreviewWorkspace: image / video / audio viewers).
 * Staged (not-yet-uploaded) files render only in the design preview mode.
 */
interface MediaPageSpec {
  /** Stable key for query isolation. */
  key: 'videos' | 'photos' | 'audio';
  /** Page title, e.g. "Videos". */
  title: string;
  /** Sidebar icon name (also the empty-state icon). */
  icon: string;
  /** Thumbnail play-mark tile — only the video view renders the card grid. */
  kind: 'video' | 'photo' | 'audio';
  /** CTA label on the upload row. */
  cta: string;
  /** HTML accept filter for the file picker + dropzone. */
  accept: string;
  /** Modal dropzone labels. */
  dropLabel: string;
  dropHint: string;
  /** Modal primary button label. */
  pickLabel: string;
  /** Human label for the stage note ("3 videos staged"). */
  unit: string;
  /** Default view chip (Figma: Videos defaults to the small grid). */
  defaultView: 'list' | 'grid';
  /** The backend media family (MIME + extension filter applied server-side). */
  mediaType: 'video' | 'image' | 'audio';
}

/** Upload session state — driven into the shared modal's controlled
 *  Uploading / Complete / Failed steps so "Uploaded" only ever shows once
 *  the backend actually accepted the transfer. */
type Phase = 'idle' | 'uploading' | 'success' | 'error';

function asDocumentResponse(media: MediaDocument): DocumentResponse {
  return {
    id: media.documentId,
    clientFileId: media.clientFileId,
    folderId: null,
    filename: media.originalName,
    originalName: media.originalName,
    mimeType: media.mimeType,
    sizeBytes: media.sizeBytes,
    sha256: null,
    version: media.version,
    isLatest: true,
    uploadedBy: null,
    uploadedAt: media.uploadedAt,
    deletedAt: null,
    retentionUntil: null,
    retentionTimezone: null,
  };
}

function MediaThumbnail({
  media,
  kind,
  index,
  canPreview,
}: {
  media: MediaDocument;
  kind: MediaPageSpec['kind'];
  index: number;
  canPreview: boolean;
}) {
  const containerRef = useRef<HTMLDivElement>(null);
  const [source, setSource] = useState<string | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);

  useEffect(() => {
    if (!canPreview) {
      setPreviewError('Preview permission is required.');
      return;
    }

    let cancelled = false;
    let objectUrl: string | null = null;
    const loadPreview = async () => {
      try {
        const blob = await filesApi.previewBlob(media.clientFileId, media.documentId);
        if (cancelled) return;
        objectUrl = URL.createObjectURL(blob);
        setSource(objectUrl);
        setPreviewError(null);
      } catch (error) {
        if (!cancelled) setPreviewError(apiErrorDetail(error));
      }
    };

    const container = containerRef.current;
    if (container && typeof IntersectionObserver !== 'undefined') {
      const observer = new IntersectionObserver(
        (entries) => {
          if (entries.some((entry) => entry.isIntersecting)) {
            observer.disconnect();
            void loadPreview();
          }
        },
        { rootMargin: '160px' },
      );
      observer.observe(container);
      return () => {
        cancelled = true;
        observer.disconnect();
        if (objectUrl) URL.revokeObjectURL(objectUrl);
      };
    }

    void loadPreview();
    return () => {
      cancelled = true;
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [canPreview, media.clientFileId, media.documentId]);

  return (
    <div
      ref={containerRef}
      className={`fd-media-thumb fd-media-thumb-${index % 3}${kind === 'audio' ? ' fd-media-thumb-audio' : ''}`}
      title={previewError ?? undefined}
    >
      {source && kind === 'video' ? (
        <video src={source} muted playsInline preload="auto" aria-label={`Video preview: ${docDisplayName(media.originalName)}`} />
      ) : source && kind === 'photo' ? (
        <img src={source} alt={docDisplayName(media.originalName)} loading="lazy" />
      ) : source && kind === 'audio' ? (
        <>
          <span aria-hidden="true">♪</span>
          <audio src={source} controls preload="none" aria-label={`Audio preview: ${docDisplayName(media.originalName)}`} />
        </>
      ) : (
        <span aria-label={previewError ? 'Preview unavailable' : 'Loading media preview'}>
          {previewError ? 'Preview unavailable' : 'Loading preview…'}
        </span>
      )}
    </div>
  );
}

function MediaPage({ spec, preview = false }: { spec: MediaPageSpec; preview?: boolean }) {
  const user = useAuthStore((s) => s.user);
  const can = useAuthStore((s) => s.hasPermission);
  const canWrite = can('client_file:write');
  const canShare = can('share_link:create');
  const canPreview = can('client_file:preview');
  const qc = useQueryClient();

  const [addOpen, setAddOpen] = useState(false);
  const [note, setNote] = useState<string | null>(null);
  /** Staged (not yet uploaded) files — design preview mode only. */
  const [staged, setStaged] = useState<File[]>([]);
  const [view, setView] = useState<'list' | 'small' | 'large'>(spec.defaultView === 'grid' ? 'small' : 'list');
  const [sortBy, setSortBy] = useState<'date' | 'name'>('date');
  const [sortDirection, setSortDirection] = useState<'asc' | 'desc'>('desc');
  const [filterText, setFilterText] = useState('');
  const [previewFor, setPreviewFor] = useState<{ doc: DocumentResponse; clientName: string; folderPath: string | null } | null>(null);
  const [destination, setDestination] = useState<{ mode: 'move' | 'copy'; docs: DestDocRef[] } | null>(null);
  const [destinationBusy, setDestinationBusy] = useState(false);
  const [destinationError, setDestinationError] = useState<string | null>(null);
  const [recycleFor, setRecycleFor] = useState<DocRow | null>(null);
  const [versionsFor, setVersionsFor] = useState<DocRow | null>(null);
  const [renaming, setRenaming] = useState<DocumentResponse | null>(null);
  const [retentionFor, setRetentionFor] = useState<DocRow | null>(null);
  const [shareFor, setShareFor] = useState<{
    cfId: string;
    target: { scope: 'DOCUMENT'; documentId: string; label: string; clientName: string };
  } | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionNote, setActionNote] = useState<string | null>(null);
  const isVideo = spec.kind === 'video';

  // ── Upload session (controlled modal mode) ──────────────────────────────
  const [phase, setPhase] = useState<Phase>('idle');
  const [progress, setProgress] = useState(0);
  const [uploadError, setUploadError] = useState<string | null>(null);
  const filesRef = useRef<File[]>([]);
  const startedRef = useRef(0);
  // Phase 1: per-file upload fractions + capture statuses, position-matched
  // to filesRef — surfaced through the shared modal's controlled steps.
  const [fileProgresses, setFileProgresses] = useState<number[]>([]);
  const [captureStatuses, setCaptureStatuses] = useState<(string | undefined)[]>([]);
  const [destinationClientFileId, setDestinationClientFileId] = useState('');
  const [destinationFolderId, setDestinationFolderId] = useState('');
  const [retryTarget, setRetryTarget] = useState<{ clientFileId: string; folderId: string | null } | null>(null);
  const clientFiles = useQuery({
    queryKey: ['client-files'],
    queryFn: () => filesApi.clientFiles(),
  });
  const driveSettings = useQuery({
    queryKey: ['firm-settings'],
    queryFn: () => filesApi.firmSettings(),
    staleTime: 5 * 60_000,
  });
  const folders = useQuery({
    queryKey: ['client-files', destinationClientFileId, 'folders'],
    queryFn: () => filesApi.folders(destinationClientFileId),
    enabled: !!destinationClientFileId,
  });

  // The firm-wide media listing for this section (GET /media/{type}): every
  // live media document the caller can read, across ALL of the firm's client
  // files, filtered server-side to this section's MIME family. Fetched on
  // every page load, so uploaded media re-appear after a refresh.
  const mediaDocs = useQuery({
    queryKey: ['media-documents', spec.mediaType, user?.tenantId, user?.firmId],
    enabled: !preview,
    queryFn: (): Promise<MediaDocument[]> => filesApi.mediaDocuments(spec.mediaType),
  });
  const rows = useMemo(() => {
    const needle = filterText.trim().toLocaleLowerCase();
    return [...(mediaDocs.data ?? [])]
      .filter((item) => !needle || `${item.originalName} ${item.clientFileName ?? ''} ${item.folderPath ?? ''}`.toLocaleLowerCase().includes(needle))
      .sort((a, b) => {
        const order = sortBy === 'name'
          ? a.originalName.localeCompare(b.originalName)
          : new Date(a.uploadedAt).getTime() - new Date(b.uploadedAt).getTime();
        return sortDirection === 'asc' ? order : -order;
      });
  }, [mediaDocs.data, filterText, sortBy, sortDirection]);

  function toDocRow(media: MediaDocument): DocRow {
    return {
      doc: asDocumentResponse(media),
      folderPath: media.folderPath,
      clientFileId: media.clientFileId,
      clientName: media.clientFileName ?? 'Client file',
    };
  }

  function refreshMedia() {
    void qc.invalidateQueries({ queryKey: ['media-documents'] });
    void qc.invalidateQueries({ queryKey: ['client-files'] });
    void qc.invalidateQueries({ queryKey: ['dashboard-recent-documents'] });
  }

  function openPreview(media: MediaDocument) {
    setActionError(null);
    setPreviewFor({
      doc: asDocumentResponse(media),
      clientName: media.clientFileName ?? 'Client file',
      folderPath: media.folderPath,
    });
  }

  function openDestination(mode: 'move' | 'copy', media: MediaDocument) {
    const row = toDocRow(media);
    setActionError(null);
    setDestinationError(null);
    setDestination({
      mode,
      docs: [{
        docId: row.doc.id,
        docName: docDisplayName(row.doc.originalName),
        clientFileId: row.clientFileId,
        clientName: row.clientName,
      }],
    });
  }

  async function runDestination(dest: FolderDest) {
    if (!destination) return;
    setDestinationBusy(true);
    setDestinationError(null);
    const selected = destination.docs[0];
    try {
      if (destination.mode === 'move') {
        await filesApi.moveDocument(selected.clientFileId, selected.docId, dest.folderId);
      } else {
        await filesApi.duplicateDocument(selected.clientFileId, selected.docId, dest.folderId);
      }
      setDestination(null);
      setActionError(null);
      setActionNote(`"${selected.docName}" ${destination.mode === 'move' ? 'moved' : 'copied'}.`);
      refreshMedia();
    } catch (error) {
      setDestinationError(apiErrorDetail(error));
    } finally {
      setDestinationBusy(false);
    }
  }

  async function deleteMedia(row: DocRow) {
    try {
      await filesApi.deleteDocument(row.clientFileId, row.doc.id);
      setRecycleFor(null);
      setActionError(null);
      setActionNote(`"${docDisplayName(row.doc.originalName)}" moved to the recycle bin.`);
      refreshMedia();
    } catch (error) {
      const detail = apiErrorDetail(error);
      setActionError(
        detail.toLowerCase().includes('retention')
          ? "This file can't be deleted because of retention."
          : detail,
      );
      setRecycleFor(null);
    }
  }

  function renderDocumentActions(media: MediaDocument) {
    const row = toDocRow(media);
    return (
      <DocRowMenu
        row={row}
        canWrite={canWrite}
        onShare={
          canShare
            ? () =>
                setShareFor({
                  cfId: row.clientFileId,
                  target: {
                    scope: 'DOCUMENT',
                    documentId: row.doc.id,
                    label: docDisplayName(row.doc.originalName),
                    clientName: row.clientName,
                  },
                })
            : undefined
        }
        onDownload={() => {
          setActionError(null);
          void filesApi
            .download(row.clientFileId, row.doc.id, docDisplayName(row.doc.originalName))
            .catch((error) => setActionError(apiErrorDetail(error)));
        }}
        onMove={() => openDestination('move', media)}
        onHistory={() => setVersionsFor(row)}
        onRename={() => setRenaming(row.doc)}
        onRetention={() => setRetentionFor(row)}
        onDuplicate={() => openDestination('copy', media)}
        onDelete={() => {
          setActionError(null);
          setRecycleFor(row);
        }}
      />
    );
  }

  // Media uploads from these pages go directly into the selected Client File
  // and optional folder, rather than the General Inbox Tray.
  const {prepare, dialog} = useUploadBatch();
  const startUpload = useMutation({
    retry: false,
    mutationFn: async ({ files, clientFileId, folderId }: {
      files: File[]; clientFileId: string; folderId: string | null;
    }) => {
      filesRef.current = files;
      setRetryTarget({ clientFileId, folderId });
      startedRef.current = 0;
      setPhase('uploading');
      setProgress(0);
      setUploadError(null);
      setFileProgresses(files.map(() => 0));
      setCaptureStatuses([]);
      files = await prepare(files, clientFileId, folderId);
      const statuses: (string | undefined)[] = new Array(files.length).fill(undefined);
      for (let i = 0; i < files.length; i++) {
        try {
          const idx = i;
          const resp = await filesApi.upload(clientFileId, files[idx], (frac) => {
            setFileProgresses((cur) => cur.map((v, j) => (j === idx ? frac : v)));
            setProgress(Math.min(99, Math.round(((startedRef.current + frac) / files.length) * 100)));
          }, folderId);
          statuses[idx] = resp.captureStatus;
          startedRef.current += 1;
        } catch (e) {
          filesRef.current = files.slice(i);
          throw new Error(uploadProblem(e));
        }
      }
      setCaptureStatuses(statuses);
      setProgress(100);
      setPhase('success');
    },
    onError: (e) => {
      setUploadError(apiErrorDetail(e));
      setPhase('error');
      void qc.invalidateQueries({queryKey: ['media-documents']});
    },
    onSuccess: (_data, variables) => {
      const { files } = variables;
      setNote(
        files.length === 1
          ? `"${files[0].name}" added to the selected Client File.`
          : `${files.length} ${spec.unit} added to the selected Client File.`,
      );
      void qc.invalidateQueries({ queryKey: ['client-files'] });
      void qc.invalidateQueries({ queryKey: ['media-documents'] });
      void qc.invalidateQueries({ queryKey: ['dashboard-recent-documents'] });
    },
  });

  // Direct media uploads are client-file writes.
  const canAdd = preview || can('client_file:write');
  const uploadState =
    phase === 'idle'
      ? undefined
      : {
          status: phase,
          progress,
          error: uploadError ?? undefined,
          fileProgress: fileProgresses,
          captureStatuses,
        };

  function closeAdd() {
    setAddOpen(false);
    if (phase !== 'idle') {
      setPhase('idle');
      setProgress(0);
      setUploadError(null);
      setFileProgresses([]);
      setCaptureStatuses([]);
    }
  }

  return (
    <div className="fd fd-media-page">
      {/* Figma 356:682-684: breadcrumb + 36px title + subtitle. */}
      <div className="fd-page-head fd-media-page-head">
        <div>
          <p className="fd-media-crumb">Smart Drive / Media</p>
          <h1>{spec.title}</h1>
          <p>Files in your firm, grouped by media type.</p>
        </div>
        {canAdd && (
          <button type="button" className="fd-btn fd-btn-primary fd-media-upload-button" onClick={() => setAddOpen(true)}>
            <Art name="upload.svg" />
            {spec.cta}
          </button>
        )}
      </div>

      {note && !uploadState && (
        <p className="fd-upload-note" role="status">
          {note}
        </p>
      )}
      {actionNote && (
        <p className="fd-upload-note" role="status">
          {actionNote}
          <button type="button" className="fd-media-dismiss" onClick={() => setActionNote(null)}>
            Dismiss
          </button>
        </p>
      )}
      {actionError && (
        <p className="fd-media-action-error" role="alert">
          {actionError}
          <button type="button" className="fd-media-dismiss" onClick={() => setActionError(null)}>
            Dismiss
          </button>
        </p>
      )}

      {/* Shared, working view and sort controls for all media sections. */}
      <div className="fd-media-toolbar">
      <div className="fd-media-views" role="tablist" aria-label="View">
        <button
          type="button"
          role="tab"
          aria-selected={view === 'list'}
          className={`fd-media-chip ${view === 'list' ? 'is-active' : ''}`}
          onClick={() => setView('list')}
        >
          List
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={view === 'small'}
          className={`fd-media-chip ${view === 'small' ? 'is-active' : ''}`}
          onClick={() => setView('small')}
        >
          Small grid
        </button>
        <button type="button" role="tab" aria-selected={view === 'large'} className={`fd-media-chip ${view === 'large' ? 'is-active' : ''}`} onClick={() => setView('large')}>
          Large grid
        </button>
      </div>
      <div className="fd-media-tools">
        <label className="fd-media-search"><span className="sr-only">Filter media</span><input value={filterText} onChange={(event) => setFilterText(event.target.value)} placeholder="Filter files…" /></label>
        <label className="fd-media-sort"><span>Sort</span><select aria-label="Sort media" value={sortBy} onChange={(event) => setSortBy(event.target.value as 'date' | 'name')}><option value="date">Date updated</option><option value="name">Name</option></select></label>
        <button type="button" className="fd-media-chip" aria-label={`Sort ${sortDirection === 'asc' ? 'descending' : 'ascending'}`} onClick={() => setSortDirection((direction) => direction === 'asc' ? 'desc' : 'asc')}>{sortDirection === 'asc' ? '↑' : '↓'}</button>
      </div>
      </div>

      {/* Content: staged files first (card grid or rows — design preview
          only), then the permanent "Upload a file" row with the CTA. */}
      {staged.length > 0 ? (
        view !== 'list' ? (
          <div className={`fd-media-grid ${view === 'large' ? 'is-large' : ''}`}>
            {staged.map((f, i) => (
              <div key={`${f.name}-${i}`} className="fd-media-card">
                <div className={`fd-media-thumb fd-media-thumb-${i % 3}`} aria-hidden="true">
                  <span>{isVideo ? '▶' : spec.kind === 'audio' ? '♪' : '◧'}</span>
                </div>
                <p className="fd-media-card-name">{f.name}</p>
                <p className="fd-media-card-meta">
                  {f.type || 'Unknown type'} · {(f.size / 1024).toFixed(0)} KB · staged
                </p>
              </div>
            ))}
          </div>
        ) : (
          <div className="fd-media-rows">
            {staged.map((f, i) => (
              <div key={`${f.name}-${i}`} className="fd-media-row">
                <div>
                  <p className="fd-media-row-name">{f.name}</p>
                  <p className="fd-media-row-meta">Staged for upload · {(f.size / 1024).toFixed(0)} KB</p>
                </div>
                <button type="button" className="fd-media-row-btn" aria-disabled>
                  Open preview
                </button>
              </div>
            ))}
          </div>
        )
      ) : null}

      {/* Figma 356:1422 / 2131: the permanent "Upload a file" row. */}
      {(preview || (!mediaDocs.isLoading && (mediaDocs.data?.length ?? 0) === 0)) && <div className={`fd-media-rows ${staged.length === 0 ? 'fd-media-rows-only' : ''}`}>
        <div className="fd-media-row">
          <div>
            <p className="fd-media-row-name">
              <span className="fd-file-icon" aria-hidden="true">
                <Art name={spec.icon} />
              </span>
              {staged.length === 0 ? 'No files yet' : 'Upload a file'}
            </p>
            <p className="fd-media-row-meta">
              {staged.length === 0
                ? `Add ${spec.title.toLowerCase()} to your firm workspace.`
                : 'Staged files are shown in design preview; uploads go to the selected Client File.'}
            </p>
          </div>
          {!canAdd && <p className="fd-loading-note">Ask your firm admin to add {spec.title.toLowerCase()}.</p>}
        </div>
      </div>}

      {/* Firm-wide media listing; all three view modes render the live rows. */}
      {!preview && rows.length > 0 && (view === 'list' ? (
        <section className="fd-panel fd-recent fd-media-results">
          <h2>
            {rows.length} {spec.unit} across your client files
          </h2>
          <div className="fd-table-head" aria-hidden="true">
            <span>File</span>
            <span>Client</span>
            <span>Updated</span>
            <span>Version</span>
          </div>
          {rows.map((d) => (
            <div className="fd-table-row" key={d.documentId}>
              <div className="fd-media-file-cell">
                <button
                  type="button"
                  className="fd-media-file-name fd-media-preview-trigger"
                  aria-label={`Preview ${docDisplayName(d.originalName)}`}
                  title="Open preview"
                  onClick={() => openPreview(d)}
                >
                  {docDisplayName(d.originalName)}
                </button>
                <Link
                  to={`/files/${encodeURIComponent(d.clientFileId)}?document=${encodeURIComponent(d.documentId)}`}
                  className="fd-attention-link fd-media-open-link"
                >
                  Open in Smart Drive →
                </Link>
                {renderDocumentActions(d)}
              </div>
              <span className="fd-media-client">{d.clientFileName ?? '—'}</span>
              <span>{new Date(d.uploadedAt).toLocaleDateString('en-GB')}</span>
              <span>v{d.version}</span>
            </div>
          ))}
        </section>
      ) : (
        <div className={`fd-media-grid ${view === 'large' ? 'is-large' : ''}`}>
          {rows.map((d, index) => (
            <article key={d.documentId} className="fd-media-card fd-media-card-link fd-media-card-wrap">
                <MediaThumbnail media={d} kind={spec.kind} index={index} canPreview={canPreview} />
                <button
                  type="button"
                  className="fd-media-card-name fd-media-preview-trigger"
                  aria-label={`Preview ${docDisplayName(d.originalName)}`}
                  onClick={() => openPreview(d)}
                >
                  {docDisplayName(d.originalName)}
                </button>
                <p className="fd-media-card-meta">
                  {d.clientFileName ?? 'Client file'} · {new Date(d.uploadedAt).toLocaleDateString('en-GB')}
                </p>
              <div className="fd-media-card-actions">{renderDocumentActions(d)}</div>
            </article>
          ))}
        </div>
      ))}
      {!preview && !mediaDocs.isLoading && (mediaDocs.data?.length ?? 0) > 0 && rows.length === 0 && (
        <p className="fd-media-no-results" role="status">No {spec.title.toLowerCase()} match this filter.</p>
      )}

      {dialog}
      <SelectFilesModal
        live={!preview}
        open={addOpen}
        onClose={closeAdd}
        title={`Select ${spec.title.toLowerCase()}`}
        accept={spec.accept}
        dropLabel={spec.dropLabel}
        dropHint={spec.dropHint}
        primaryLabel={spec.pickLabel}
        onFilesSelected={(files) => {
          if (preview) {
            // Design preview has no backend: stage the selection; the modal
            // animates on its own.
            setStaged((cur) => [...cur, ...Array.from(files)]);
            return;
          }
          if (files.length > 0) {
            if (!destinationClientFileId) return;
            setNote(null);
            void startUpload.mutate({
              files: Array.from(files),
              clientFileId: destinationClientFileId,
              folderId: destinationFolderId || null,
            });
          }
        }}
        destination={
          preview ? undefined : (
            <div className="fd-inbox-dest">
              <div>
                <b>Upload destination</b>
                <p>Select the Client File and folder where this media should be saved.</p>
                <select
                  aria-label="Destination client file"
                  value={destinationClientFileId}
                  onChange={(event) => {
                    setDestinationClientFileId(event.target.value);
                    setDestinationFolderId('');
                  }}
                  style={{ width: '100%', marginTop: 8 }}
                >
                  <option value="">Select a client file</option>
                  {(clientFiles.data ?? []).map((client) => (
                    <option key={client.id} value={client.id}>{client.name}</option>
                  ))}
                </select>
                {destinationClientFileId ? (
                  <select
                    aria-label="Destination folder"
                    value={destinationFolderId}
                    onChange={(event) => setDestinationFolderId(event.target.value)}
                    style={{ width: '100%', marginTop: 8 }}
                  >
                    <option value="">Client File root</option>
                    {(folders.data ?? []).map((folder) => (
                      <option key={folder.id} value={folder.id}>{folder.path}</option>
                    ))}
                  </select>
                ) : null}
              </div>
            </div>
          )
        }
        canConfirm={() => preview || !!destinationClientFileId}
        uploadState={preview ? undefined : uploadState}
        onRetry={
          preview
            ? undefined
            : () => {
                if (filesRef.current.length > 0 && retryTarget) {
                  setNote(null);
                  void startUpload.mutate({
                    files: filesRef.current,
                    clientFileId: retryTarget.clientFileId,
                    folderId: retryTarget.folderId,
                  });
                }
              }
        }
        completeNote={
          preview
            ? undefined
            : 'Your media was uploaded directly to the selected Client File folder.'
        }
      />
      {destination && (
        <FolderDestinationBrowser
          mode={destination.mode}
          docs={destination.docs}
          busy={destinationBusy}
          error={destinationError}
          onConfirm={(dest) => void runDestination(dest)}
          onClose={() => {
            setDestination(null);
            setDestinationError(null);
          }}
        />
      )}
      {recycleFor && (
        <ConfirmRecycleModal
          title="Move to Recycle Bin?"
          subject={docDisplayName(recycleFor.doc.originalName)}
          lines={[
            `From: ${recycleFor.clientName} / ${recycleFor.folderPath ?? 'Client File root'}.`,
            `Stored in the Recycle Bin for ${driveSettings.data?.recycleBinRecoveryDays ?? 30} days. You can restore it during that time.`,
          ]}
          onConfirm={() => deleteMedia(recycleFor)}
          onClose={() => setRecycleFor(null)}
        />
      )}
      {versionsFor && (
        <VersionsModal
          cfId={versionsFor.clientFileId}
          documentId={versionsFor.doc.id}
          onClose={() => {
            setVersionsFor(null);
            refreshMedia();
          }}
        />
      )}
      {renaming && (
        <RenameModal
          document={renaming}
          onClose={() => setRenaming(null)}
          onDone={refreshMedia}
        />
      )}
      {retentionFor && (
        <RetentionModal
          cfId={retentionFor.clientFileId}
          documentId={retentionFor.doc.id}
          doc={retentionFor.doc}
          onClose={() => setRetentionFor(null)}
          onDone={refreshMedia}
        />
      )}
      {shareFor && (
        <CreateShareLinkModal
          cfId={shareFor.cfId}
          target={shareFor.target}
          onClose={() => setShareFor(null)}
        />
      )}
      {previewFor && (
        <DocumentPreviewWorkspace
          cfId={previewFor.doc.clientFileId}
          doc={previewFor.doc}
          clientName={previewFor.clientName}
          folderPath={previewFor.folderPath}
          onClose={() => setPreviewFor(null)}
        />
      )}
    </div>
  );
}

const VIDEOS: MediaPageSpec = {
  key: 'videos',
  title: 'Videos',
  icon: 'video.svg',
  kind: 'video',
  cta: 'Add videos',
  accept: 'video/*',
  dropLabel: 'Drop videos here',
  dropHint: 'or choose a video from your device.',
  pickLabel: 'Choose video',
  unit: 'videos',
  defaultView: 'grid',
  mediaType: 'video',
};

const PHOTOS: MediaPageSpec = {
  key: 'photos',
  title: 'Photos / Images',
  icon: 'photo.svg',
  kind: 'photo',
  cta: 'Add photos',
  accept: 'image/*',
  dropLabel: 'Drop photos here',
  dropHint: 'or choose an image from your device.',
  pickLabel: 'Choose image',
  unit: 'images',
  defaultView: 'list',
  mediaType: 'image',
};

const AUDIO: MediaPageSpec = {
  key: 'audio',
  title: 'Audio',
  icon: 'audio.svg',
  kind: 'audio',
  cta: 'Add audio',
  accept: 'audio/*',
  dropLabel: 'Drop audio here',
  dropHint: 'or choose an audio file from your device.',
  pickLabel: 'Choose audio',
  unit: 'audio files',
  defaultView: 'list',
  mediaType: 'audio',
};

export function FirmVideos({ preview = false }: { preview?: boolean }) {
  return <MediaPage spec={VIDEOS} preview={preview} />;
}

export function FirmPhotos({ preview = false }: { preview?: boolean }) {
  return <MediaPage spec={PHOTOS} preview={preview} />;
}

export function FirmAudio({ preview = false }: { preview?: boolean }) {
  return <MediaPage spec={AUDIO} preview={preview} />;
}
