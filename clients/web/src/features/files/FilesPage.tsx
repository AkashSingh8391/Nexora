import { useUploadBatch, uploadProblem } from './useUploadBatch';
import { FolderActions } from './components/FolderActions';
  /**
 * Sprint 3 — Smart Drive (§7.2–7.5, §10).
 *
 * Client files → documents (per folder) → versions / recycle bin / share
 * links / retention. Left rail lists the firm's client files; the main panel
 * shows the selected file's documents with an upload, a folder tree, and
 * per-document actions. Everything is gated on the caller's RBAC
 * permissions (client_file:read / client_file:write / share_link:*).
 */
import { useEffect, useMemo, useRef, useState, type DragEvent as ReactDragEvent } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import { Art } from '../onboarding/Onboarding';
import { Badge } from '../../components/ui';
import { CaptureStatusBadge } from '../../components/ui/CaptureStatusBadge';
import DocumentPreviewWorkspace from './DocumentPreviewWorkspace';
import {
  filesApi,
  DOCUMENT_STATUSES,
  type DocumentResponse,
  type DocumentStatus,
  type DocumentUploadResponse,
  type FolderResponse,
} from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import FolderDestinationBrowser, { type DestDocRef } from './FolderDestinationBrowser';
import SelectFilesModal from '../workspace/SelectFilesModal';
import { DocRowMenu } from './components/DocRowMenu';
import { DocDrillRow } from './components/DocDrillRow';
import { FolderDrillRow } from './components/FolderDrillRow';
import { ShareLinksModal } from './components/ShareLinksModal';
import { VersionsModal } from './components/VersionsModal';
import { CreateShareLinkModal } from './components/CreateShareLinkModal';
import { ConfirmRecycleModal } from './components/ConfirmRecycleModal';
import { MoveFolderConfirmModal } from './components/MoveFolderConfirmModal';
import { RenameModal } from './components/RenameModal';
import { RetentionModal } from './components/RetentionModal';
import { RenameFolderModal } from './components/RenameFolderModal';
import { MoveFolderModal } from './components/MoveFolderModal';
import { NewFolderModal } from './components/NewFolderModal';
import { DocRow, fmtDate, docDisplayName } from './components/shared';
import '../workspace/firm-dashboard.css';

// ── Drive v2 (V28): status + view helpers ──────────────────────────────────
/** Human label for a §7.2 document status (the strip's pill). */
const STATUS_LABEL: Record<DocumentStatus, string> = {
  REQUESTED: 'Requested',
  RECEIVED: 'Received',
  SIGNED: 'Signed',
  LOCKED: 'Locked',
  PAID: 'Paid',
  ARCHIVED: 'Archived',
};
function statusLabel(s?: string): string {
  return STATUS_LABEL[(s ?? 'REQUESTED') as DocumentStatus] ?? (s ?? 'Requested');
}

/**
 * One component, three routes (Figma "Sprint 3 — Client File" flow):
 *   /files                                   → Smart Drive (all client cards)
 *   /files/:cfId                             → that client file's root docs
 *                                             + its folder list (131:68)
 *   /files/:cfId/folders/:folderId           → that folder's documents (132:112)
 * The client card row links OUT to the :cfId route; each folder row links
 * OUT to the :folderId route; the back links climb back to the parent.
 */
export default function FilesPage() {
  const { cfId, folderId } = useParams<{ cfId?: string; folderId?: string }>();
  const navigate = useNavigate();
  const inClientFile = !!cfId; // /files/:cfId[ /folders/:folderId]
  const inFolder = !!cfId && !!folderId;

  const hasPermission = useAuthStore((s) => s.hasPermission);
  const canWrite = hasPermission('client_file:write');
  const canShare = hasPermission('share_link:create');

  /** What the "Create share link" modal is building a link for. */
  const [shareFor, setShareFor] = useState<{
    cfId: string;
    /** 'DOCUMENT' = a specific document (its latest bytes); 'FOLDER' = every
     *  live document in the folder (§10 v2). */
    scope: 'DOCUMENT' | 'FOLDER';
    /** DOCUMENT scope: the document to share. */
    documentId?: string | null;
    /** FOLDER scope: the folder to share. */
    folderId?: string | null;
    /** Display label (the document / client-file / folder name). */
    label: string;
    clientName: string;
  } | null>(null);

  const [uploadOpen, setUploadOpen] = useState(false);
  const [uploadFolder, setUploadFolder] = useState<FolderResponse | null>(null);
  const [shareOpen, setShareOpen] = useState(false);
  /** Drive v2: which target to preselect when the share modal opens from a
   *  row/folder "Share" action. cfId = the client file, docId = a specific
   *  document, folderId = a specific folder (mutually exclusive). null =
   *  open the generic share-modal (no preset, "latest document"). */
  const [sharePreset, setSharePreset] = useState<{ cfId: string; docId?: string; folderId?: string } | null>(null);
  const [versionsFor, setVersionsFor] = useState<{ cfId: string; doc: DocumentResponse } | null>(null);
  const [renaming, setRenaming] = useState<DocumentResponse | null>(null);
  const [retentionFor, setRetentionFor] = useState<{ cfId: string; doc: DocumentResponse } | null>(null);
  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderParent, setNewFolderParent] = useState<string | null>(null);
  const [financialYearInput, setFinancialYearInput] = useState('');
  const [renamingFolder, setRenamingFolder] = useState<{ cfId: string; folder: FolderResponse } | null>(null);
  const [movingFolder, setMovingFolder] = useState<{ cfId: string; folder: FolderResponse } | null>(null);
  // ── Folder drag-and-drop move (Smart Drive "Folders" card) ─────────────
  // The folder being dragged; set on dragstart, cleared on drop / dragend.
  const [dragFolder, setDragFolder] = useState<{ cfId: string; folder: FolderResponse } | null>(null);
  /** The drop zone the dragged folder is currently over: a folder id, the
   *  literal 'root' (the client-file root), or null (not over any). Drives
   *  the per-row highlight (valid = purple ring, invalid = maroon). */
  const [folderDropTarget, setFolderDropTarget] = useState<string | 'root' | null>(null);
  /** A staged (not yet applied) folder move — the confirm dialog. */
  const [moveConfirm, setMoveConfirm] = useState<{
    cfId: string;
    folder: FolderResponse;
    /** The destination parent; null = the client-file root. */
    dest: string | null;
    /** The destination's display name (null for the root). */
    destName: string | null;
  } | null>(null);
  const [previewDoc, setPreviewDoc] = useState<{ cfId: string; doc: DocumentResponse } | null>(null);
  /** What the "Move to recycle bin?" confirm dialog (Figma 153:626) is
   *  about. Staged by any delete trigger; the modal's confirm button runs
   *  [onConfirm] (the actual API call). */
  const [recycleFor, setRecycleFor] = useState<{
    title: string;
    /** The file(s) being moved — the bold subject line. */
    subject: string;
    lines: string[];
    onConfirm: () => void | Promise<void>;
  } | null>(null);
  const [search, setSearch] = useState('');
  const [sourceFilter, setSourceFilter] = useState('');

  // ── File Explorer destination browser: single + bulk Move/Copy ─────────
  // One reusable browser for all four operations (spec §4/§6/§10 — single and
  // bulk share the same destination-selection interface + navigation).
  const [destOp, setDestOp] = useState<{ mode: 'move' | 'copy'; docs: DestDocRef[] } | null>(null);
  const [destBusy, setDestBusy] = useState(false);
  const [destError, setDestError] = useState<string | null>(null);

  // ── Drive v2 (V28): sort, view, favourites filter, status strip, bulk select ──
  const [sortBy, setSortBy] = useState<'name' | 'date'>('date');
  const [sortDir, setSortDir] = useState<'asc' | 'desc'>('desc');
  const [starredOnly, setStarredOnly] = useState(false);
  const [statusFilter, setStatusFilter] = useState<DocumentStatus | ''>('');
  const [view, setView] = useState<'list' | 'grid'>('list');
  /** Document ids the user has ticked in the table (bulk move / copy / delete). */
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  /** Bulk op in flight — the action bar shows a busy state and the result. */
  const [bulkBusy, setBulkBusy] = useState<'move' | 'copy' | 'delete' | null>(null);
  const [bulkResult, setBulkResult] = useState<string | null>(null);

  // The firm's CLIENT FILES (each has a matterRef + name) — the "Client
  // folders" card row on the Smart Drive landing page.
  const cfList = useQuery({
    queryKey: ['client-files'],
    queryFn: () => filesApi.clientFiles(),
    staleTime: 60_000,
  });
  const driveSettings = useQuery({
    queryKey: ['firm-settings'],
    queryFn: () => filesApi.firmSettings(),
    staleTime: 5 * 60_000,
  });
  const cfs = cfList.data ?? [];

  // On the Smart Drive landing the search row filters the table; the client
  // file / folder pages drill into a concrete client, so targetCfId comes
  // from the route when present, else falls back to the first client file.
  const targetCfId = cfId ?? cfs[0]?.id ?? null;
  const selected = cfs.find((c) => c.id === targetCfId) ?? null;

  // Figma: the table lists documents across the firm's client files with a
  // Client column (aggregated like the dashboard's recent-documents query),
  // optionally filtered to the selected client folder card.
  const allDocs = useQuery({
    queryKey: ['client-files', 'all-documents'],
    enabled: cfs.length > 0,
    queryFn: async (): Promise<DocRow[]> =>
      (
        await Promise.all(
          cfs.map((cf) => filesApi.documents(cf.id).catch(() => [] as DocumentResponse[])),
        )
      ).flatMap((docs, i) => docs.filter((d) => !d.deletedAt).map((d) => ({ doc: d, clientFileId: cfs[i].id, clientName: cfs[i].name }))),
  });

  const [params, setParams] = useSearchParams();
  const requestedDoc = params.get('document');
  useEffect(() => {
    if (!requestedDoc || !cfId || !cfList.isSuccess || allDocs.isFetching) return;
    if (cfList.data.some(file => file.id === cfId) && !allDocs.isSuccess) return;
    const match = allDocs.data?.find(row => row.clientFileId === cfId && row.doc.id === requestedDoc);
    if (match && cfList.data.some(file => file.id === cfId)) {
      setPreviewDoc({ cfId, doc: match.doc });
    }
    const next = new URLSearchParams(params);
    next.delete('document');
    setParams(next, { replace: true });
  }, [requestedDoc, cfId, cfList.isSuccess, cfList.data, allDocs.isFetching, allDocs.isSuccess, allDocs.data, params, setParams]);

  const folders = useQuery({
    queryKey: ['client-files', targetCfId, 'folders'],
    queryFn: () => (targetCfId ? filesApi.folders(targetCfId) : Promise.resolve([])),
    enabled: !!targetCfId,
  });
  const financialYearMutation = useMutation({
    mutationFn: (startYear: number) => filesApi.createFinancialYear(targetCfId!, startYear),
    onSuccess: async () => {
      await qc.invalidateQueries({ queryKey: ['client-files', targetCfId, 'folders'] });
      setFinancialYearInput('');
    },
  });

  /** Every folder that is the dragged folder itself or any of its
   *  descendants (transitive) — these are the PROHIBITED drop targets
   *  (a folder can't be moved into itself or its own sub-tree). */
  const forbiddenDestIds = useMemo(() => {
    if (!dragFolder) return new Set<string>();
    const all = folders.data ?? [];
    const byParent = new Map<string, FolderResponse[]>();
    for (const f of all) {
      const key = f.parentId ?? '';
      byParent.set(key, [...(byParent.get(key) ?? []), f]);
    }
    const set = new Set<string>([dragFolder.folder.id]);
    let frontier = [dragFolder.folder.id];
    while (frontier.length > 0) {
      const next: string[] = [];
      for (const id of frontier) {
        for (const child of byParent.get(id) ?? []) {
          if (!set.has(child.id)) {
            set.add(child.id);
            next.push(child.id);
          }
        }
      }
      frontier = next;
    }
    return set;
  }, [dragFolder, folders.data]);

  /** A destination (folder id or the root) is valid for the dragged folder
   *  when: it is not the folder itself / a descendant (no cycles), it is
   *  inside the SAME client file the drag started in (no cross-file move),
   *  and the caller has write access. The root is always a valid target
   *  (there is no "drop into the dragged folder at root" case). */
  function canDropFolderAt(dest: string | 'root'): boolean {
    if (!dragFolder || !targetCfId) return false;
    if (dragFolder.cfId !== targetCfId) return false; // cross-file drag
    if (!canWrite) return false;
    if (dest === 'root') return true;
    return !forbiddenDestIds.has(dest); // not itself / not a descendant
  }

  // The table lists documents across the firm's client files, filtered to
  // the search row (document name / client). Landing view only — once you
  // click a client card you navigate to /files/:cfId instead.
  const rows = (allDocs.data ?? []).filter((r) => {
    if (cfId && r.clientFileId !== cfId) return false;
    if (search) {
      const q = search.toLowerCase();
      const hay = `${r.doc.originalName} ${r.clientName}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    if (sourceFilter === 'upload' && !r.doc.uploadedBy) return false;
    if (sourceFilter === 'shared' && r.doc.uploadedBy) return false;
    return true;
  });

  // Drive v2: apply the Starred filter, the §7.2 status strip, and the sort
  // to the base rows. Starred floats to the top in both directions (matching
  // the server's ORDER BY) — the list is already starred-first when the API
  // sorts, but the aggregated landing view sorts client-side, so re-apply it.
  const visibleRows = useMemo(() => {
    let out = rows;
    if (starredOnly) out = out.filter((r) => r.doc.starred);
    if (statusFilter) out = out.filter((r) => (r.doc.status ?? 'REQUESTED') === statusFilter);
    out = [...out].sort((a, b) => {
      // Starred always floats to the top, regardless of the chosen column/dir.
      if (!!a.doc.starred !== !!b.doc.starred) return a.doc.starred ? -1 : 1;
      const c =
        sortBy === 'name'
          ? a.doc.originalName.localeCompare(b.doc.originalName, undefined, { sensitivity: 'base' })
          : new Date(a.doc.uploadedAt).getTime() - new Date(b.doc.uploadedAt).getTime();
      return sortDir === 'asc' ? c : -c;
    });
    return out;
  }, [rows, starredOnly, statusFilter, sortBy, sortDir]);

  // The §7.2 status strip: which statuses are present among the visible rows
  // (the strip shows a count per status so a click filters to that column).
  const statusCounts = useMemo(() => {
    const m = new Map<string, number>();
    for (const r of visibleRows) m.set(r.doc.status ?? 'REQUESTED', (m.get(r.doc.status ?? 'REQUESTED') ?? 0) + 1);
    return m;
  }, [visibleRows]);

  // Bulk selection is scoped to the documents currently visible. Prune ids
  // that scrolled out of the (filtered/sorted) set so the bar count stays true.
  useEffect(() => {
    setSelectedIds((prev) => {
      if (prev.size === 0) return prev;
      const visible = new Set(visibleRows.map((r) => r.doc.id));
      const next = new Set([...prev].filter((id) => visible.has(id)));
      return next.size === prev.size ? prev : next;
    });
  }, [visibleRows]);

  // The folder the :folderId route points at (Figma 132:112 view). A
  // stale/unknown id resolves to `null` so the page falls back to the
  // client-file root view instead of showing a blank folder.
  const activeFolder = useMemo(
    () =>
      inFolder ? (folders.data ?? []).find((f) => f.id === folderId) ?? null : null,
    [inFolder, folderId, folders.data],
  );
  // Root documents = docs in the selected client file that live outside any
  // folder (folderId is null). Shown on the client-file view (131:68).
  const rootDocs = useMemo(
    () =>
      (allDocs.data ?? [])
        .filter((r) => r.clientFileId === targetCfId && !r.doc.folderId)
        .map((r) => r.doc),
    [allDocs.data, targetCfId],
  );
  // Documents inside the open folder. Shown on the folder view (132:112).
  const folderDocs = useMemo(
    () =>
      (allDocs.data ?? [])
        .filter((r) => activeFolder && r.clientFileId === targetCfId && r.doc.folderId === activeFolder.id)
        .map((r) => r.doc),
    [allDocs.data, activeFolder, targetCfId],
  );
  // Per-folder document counts for the client-file view's "N documents"
  // column (Figma 131:64). Keyed by folder id within the selected client.
  const folderCounts = useMemo(() => {
    const map = new Map<string, number>();
    for (const r of allDocs.data ?? []) {
      if (r.clientFileId !== targetCfId || !r.doc.folderId) continue;
      map.set(r.doc.folderId, (map.get(r.doc.folderId) ?? 0) + 1);
    }
    return map;
  }, [allDocs.data, targetCfId]);

  const [progress, setProgress] = useState<number | null>(null);
  const [fileProgresses, setFileProgresses] = useState<number[]>([]);
  const uploadProgressByFile = useRef<number[]>([]);
  const qc = useQueryClient();
  const refetch = () => {
    qc.invalidateQueries({ queryKey: ['client-files'] });
    qc.invalidateQueries({ queryKey: ['client-files', 'all-documents'] });
    qc.invalidateQueries({ queryKey: ['dashboard-recent-documents'] });
  };

  const [uploadError, setUploadError] = useState<string | null>(null);
  const [docError, setDocError] = useState<string | null>(null);
  /** Last chosen set — the modal's Failed-step "Retry" re-sends these. */
  const [pendingUpload, setPendingUpload] = useState<{
    files: File[];
    folderId: string | null;
    clientFileId: string | null;
  } | null>(null);
  /**
   * Sprint 4 — per-document capture status observed from this session's own
   * upload responses. The document listing API doesn't return captureStatus
   * (it lives only on the upload response), so the listing badge is sourced
   * from here — documents uploaded this session show their status; everything
   * else shows nothing rather than guessing.
   */
  const [captureStatusByDoc, setCaptureStatusByDoc] = useState<Record<string, string>>({});
  const {prepare, dialog} = useUploadBatch();
  const uploadMut = useMutation({
    retry: false,
    mutationFn: async ({ files, folderId, clientFileId }: {
      files: File[];
      folderId: string | null;
      clientFileId: string | null;
    }) => {
      setUploadError(null);
      setProgress(0);
      const batch = await prepare(files, clientFileId, folderId);
      uploadProgressByFile.current = batch.map(() => 0);
      setFileProgresses(batch.map(() => 0));
      const results: PromiseFulfilledResult<DocumentUploadResponse>[] = [];
      for (const [i, file] of batch.entries()) {
        const reportProgress = (fraction: number) => {
          uploadProgressByFile.current[i] = fraction;
          setFileProgresses([...uploadProgressByFile.current]);
          setProgress((i + fraction) / batch.length);
        };
        try {
          const value = clientFileId ? await filesApi.upload(clientFileId, file, reportProgress, folderId)
            : await filesApi.uploadInbox(file, reportProgress);
          results.push({status: 'fulfilled', value});
        } catch (e) {
          setPendingUpload({files: batch.slice(i), clientFileId, folderId});
          refetch();
          void qc.invalidateQueries({queryKey: ['inbox-documents']});
          throw new Error(uploadProblem(e));
        }
      }
      setProgress(1);
      setFileProgresses(batch.map(() => 1));
      return results;
    },
    onSuccess: (outcomes) => {
      // The modal renders its Complete step from the real outcome and
      // closes on its own "Done" button — do not close it here.
      const statuses: Record<string, string> = {};
      for (const { value } of outcomes) {
        if (value.captureStatus) statuses[value.documentId] = value.captureStatus;
      }
      if (Object.keys(statuses).length > 0) {
        setCaptureStatusByDoc((prev) => ({ ...prev, ...statuses }));
      }
      refetch();
      void qc.invalidateQueries({ queryKey: ['inbox-documents'] });
    },
    onError: (e) => {
      // Keep the modal open so the user sees the failure and can retry.
      setUploadError(apiErrorDetail(e));
    },
  });

  // ── Drive v2 (V28): drag-drop upload onto the documents card ─────────────
  // Dropping files bypasses the modal. On Smart Drive's landing page they go
  // to the General Inbox Tray; inside a client file they are pre-assigned to
  // that file / active folder. A rejected file surfaces as an upload error.
  const [dropActive, setDropActive] = useState(false);
  const dropDepth = useRef(0);
  function handleDrop(e: ReactDragEvent) {
    e.preventDefault();
    dropDepth.current = 0;
    setDropActive(false);
    // A dragged DOCUMENT row (bulk reorder between views) or a FOLDER row
    // (folder drag-and-drop move) is not an upload.
    if (e.dataTransfer.types.includes('text/haawks-doc') || e.dataTransfer.types.includes('text/haawks-folder')) return;
    if (!canWrite) return;
    const files = Array.from(e.dataTransfer.files);
    if (files.length === 0) return;
    // Reuse the same mutation so progress + outcome are identical to the
    // modal path; the modal's open state is simply not set.
    setUploadFolder(cfId ? activeFolder : null);
    setProgress(0);
    setUploadOpen(true);
    uploadMut.mutate({
      files,
      folderId: cfId ? activeFolder?.id ?? null : null,
      clientFileId: cfId ?? null,
    });
  }
  function handleDragOver(e: ReactDragEvent) {
    if (!canWrite) return;
    e.preventDefault(); // required to allow the drop
    if (e.dataTransfer.types.includes('text/haawks-doc') || e.dataTransfer.types.includes('text/haawks-folder')) return;
    dropDepth.current += 1;
    setDropActive(true);
  }
  function handleDragLeave() {
    dropDepth.current = Math.max(0, dropDepth.current - 1);
    if (dropDepth.current === 0) setDropActive(false);
  }

  // Row actions resolve the owning client file from the row itself (the
  // table aggregates across client files, not just the selected one).
  function downloadDoc(row: DocRow) {
    void filesApi.download(row.clientFileId, row.doc.id, docDisplayName(row.doc.originalName)).catch(() => undefined);
  }
  async function stageRecycleConfirmation(
    rows: DocRow[],
    title: string,
    subject: string,
    onConfirm: () => void | Promise<void>,
  ) {
    const fileIds = [...new Set(rows.filter((row) => row.doc.folderId).map((row) => row.clientFileId))];
    const folderTrees = new Map<string, FolderResponse[]>();
    await Promise.all(fileIds.map(async (fileId) => {
      try {
        const tree = await qc.fetchQuery({
          queryKey: ['client-files', fileId, 'folders'],
          queryFn: () => filesApi.folders(fileId),
          staleTime: 5 * 60_000,
        });
        folderTrees.set(fileId, tree);
      } catch {
        // Still allow recycle; the confirmation will identify the current folder
        // generically if its path cannot be loaded.
      }
    }));
    const locations = [...new Set(rows.map((row) => {
      if (!row.doc.folderId) return `${row.clientName} / Client File root`;
      const path = folderTrees.get(row.clientFileId)?.find((folder) => folder.id === row.doc.folderId)?.path;
      return `${row.clientName} / ${path ?? 'current folder'}`;
    }))];
    const shownLocations = locations.slice(0, 3);
    if (locations.length > shownLocations.length) {
      shownLocations.push(`and ${locations.length - shownLocations.length} more locations`);
    }
    let recoveryDays = driveSettings.data?.recycleBinRecoveryDays;
    if (recoveryDays == null) {
      try {
        recoveryDays = (await qc.fetchQuery({
          queryKey: ['firm-settings'],
          queryFn: () => filesApi.firmSettings(),
          staleTime: 5 * 60_000,
        })).recycleBinRecoveryDays;
      } catch {
        recoveryDays = 30;
      }
    }
    setRecycleFor({
      title,
      subject,
      lines: [
        `From: ${shownLocations.join('; ')}.`,
        `Stored in the Recycle Bin for ${recoveryDays} days. You can restore ${rows.length === 1 ? 'it' : 'them'} during that time.`,
      ],
      onConfirm,
    });
  }
  // Soft delete → recycle bin. A retention-protected document is refused
  // (409) — that's the correct behavior, so surface it, not a silent no-op.
  function deleteDoc(row: DocRow) {
    void stageRecycleConfirmation(
      [row],
      'Move to Recycle Bin?',
      docDisplayName(row.doc.originalName),
      () =>
        filesApi
          .deleteDocument(row.clientFileId, row.doc.id)
          .then(() => {
            setDocError(null);
            refetch();
          })
          .catch((e) => {
            const detail = apiErrorDetail(e);
            setDocError(
              detail.toLowerCase().includes('retention')
                ? "This file can't be deleted because of retention."
                : detail,
            );
          }),
    );
  }

  // ── Drive v2: star + status + bulk ops ─────────────────────────────────
  function toggleStar(row: DocRow) {
    filesApi
      .toggleStar(row.clientFileId, row.doc.id)
      .then(() => refetch())
      .catch((e) => setDocError(apiErrorDetail(e)));
  }
  function setStatus(row: DocRow, status: DocumentStatus) {
    filesApi
      .setDocumentStatus(row.clientFileId, row.doc.id, status)
      .then(() => refetch())
      .catch((e) => setDocError(apiErrorDetail(e)));
  }
  /** Tick / untick a row in the bulk selection. */
  function toggleSelect(id: string, on: boolean) {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (on) next.add(id);
      else next.delete(id);
      return next;
    });
  }
  function toggleSelectAll() {
    const allVisible = visibleRows.length > 0 && visibleRows.every((r) => selectedIds.has(r.doc.id));
    setSelectedIds(allVisible ? new Set() : new Set(visibleRows.map((r) => r.doc.id)));
  }

  // ── File Explorer destination browser: open/execute for Move & Copy ─────
  /** Open the shared destination browser for one document (single Move/Copy). */
  function openDest(mode: 'move' | 'copy', docs: DestDocRef[]) {
    setDestError(null);
    setDestOp({ mode, docs });
  }
  /** Open the browser for everything ticked in the bulk bar (bulk Move/Copy).
   *  Single and bulk use the SAME browser + navigation logic (spec §4/§6). */
  function openDestBulk(mode: 'move' | 'copy') {
    const docs = rows.filter((r) => selectedIds.has(r.doc.id)).map((r) => ({
      docId: r.doc.id,
      docName: docDisplayName(r.doc.originalName),
      clientFileId: r.clientFileId,
      clientName: r.clientName,
    }));
    if (docs.length === 0) return;
    openDest(mode, docs);
  }
  /** Run the confirmed move/copy: single docs use the single endpoints,
   *  multiples use the bulk endpoints. Docs in other clients stay in place
   *  (the server skips + validates the destination independently). */
  async function runDest(dest: { clientFileId: string; folderId: string | null }) {
    if (!destOp) return;
    const { mode, docs: selDocs } = destOp;
    const ids = selDocs.map((d) => d.docId);
    setDestBusy(true);
    setDestError(null);
    let affected = 0;
    let skipped = 0;
    try {
      if (mode === 'move') {
        if (ids.length === 1) {
          const res = await filesApi.moveDocument(dest.clientFileId, ids[0], dest.folderId);
          affected = res ? 1 : 0;
        } else {
          const res = await filesApi.bulkMove(dest.clientFileId, ids, dest.folderId);
          affected = res.moved;
        }
        // The move endpoint skips docs from other clients without reporting
        // them, so derive the skip count here.
        skipped = selDocs.length - affected;
      } else {
        if (ids.length === 1) {
          const res = await filesApi.duplicateDocument(dest.clientFileId, ids[0], dest.folderId);
          affected = res ? 1 : 0;
        } else {
          const res = await filesApi.bulkCopy(dest.clientFileId, ids, dest.folderId);
          affected = res.affected;
          // The server reports the skips (missing source bytes / foreign
          // client file) directly.
          skipped = res.skipped.length;
        }
      }
      setDestOp(null);
      setBulkBusy(null);
      setBulkResult(
        skipped > 0 ? `${affected} ${mode}d · ${skipped} skipped` : `${affected} ${mode}d`,
      );
      if (ids.length > 1) setSelectedIds(new Set());
      refetch();
    } catch (e) {
      // Keep the browser open with the failure visible (error state, §10).
      setDestError(apiErrorDetail(e));
    } finally {
      setDestBusy(false);
    }
  }

  /** Bulk soft-delete of the ticked rows (recycle bin; retention-protected
   *  items are skipped server-side). */
  async function runBulkDelete() {
    if (selectedIds.size === 0) return;
    setBulkBusy('delete');
    setBulkResult(null);
    try {
      // Group selected docs by their owning client file (the landing table
      // aggregates across the firm's client files, so a selection may span
      // several files — each bulk call is per-file).
      const byFile = new Map<string, string[]>();
      for (const r of visibleRows) {
        if (!selectedIds.has(r.doc.id)) continue;
        const ids = byFile.get(r.clientFileId) ?? [];
        ids.push(r.doc.id);
        byFile.set(r.clientFileId, ids);
      }
      let affected = 0;
      const skipped: string[] = [];
      for (const [cfid, ids] of byFile) {
        const res = await filesApi.bulkDelete(cfid, ids);
        affected += res.affected;
        for (const s of res.skipped) skipped.push(s);
      }
      setBulkResult(skipped.length ? `${affected} deleted · ${skipped.length} skipped (retention)` : `${affected} deleted`);
      setSelectedIds(new Set());
      refetch();
    } catch (e) {
      setBulkResult(`Bulk delete failed — ${apiErrorDetail(e)}`);
    } finally {
      setBulkBusy(null);
    }
  }

  /**
   * Real, caller-owned upload outcome for the modal. "Uploaded"/complete is
   * only ever shown when the backend accepted the file; a rejected upload
   * (e.g. the MIME gate's 400 on an .html) surfaces as the Failed step with
   * the server's message instead of a misleading "Uploaded".
   */
  const uploadState =
    uploadMut.isPending
      ? { status: 'uploading' as const, progress: progress ?? 0, fileProgress: fileProgresses }
      : uploadMut.isSuccess
        ? {
            status: 'success' as const,
            progress: 1,
            fileProgress: fileProgresses,
            // Sprint 4: per-file capture status, POSITION-matched to the
            // modal's selected list (mutationFn returns fulfilled outcomes
            // in file order). A file whose response had no status gets an
            // undefined slot → no badge for that file, others unaffected.
            captureStatuses: (uploadMut.data ?? []).map(({ value }) => value.captureStatus),
          }
        : uploadMut.isError || uploadError
          ? { status: 'error' as const, error: uploadError ?? apiErrorDetail(uploadMut.error) }
          : undefined;

  const folderActions = (folder: FolderResponse) => canWrite && cfId && (
    <FolderActions folder={folder} folders={folders.data ?? []} cfId={cfId} refresh={refetch}
      create={() => { setNewFolderParent(folder.id); setNewFolderOpen(true); }}
      rename={() => setRenamingFolder({cfId, folder})}
      move={() => setMovingFolder({cfId, folder})} />
  );

  return (
    <div className="fd fd-sd">
      {inClientFile ? (
        /* ── Client-file / folder pages (Figma 131:68 / 132:112) ──
           /files/:cfId shows the root documents + the folder list;
           /files/:cfId/folders/:folderId shows that folder's documents.
           The back link climbs out one level. */
        <>
          <div className="fd-sd-drill-back">
            <Link to={inFolder ? `/files/${cfId}` : '/files'}>
              ← {inFolder ? `${selected?.name ?? 'client'} folders` : 'Smart Drive'}
            </Link>
          </div>

          {selected ? (
            inFolder && activeFolder ? (
              /* ── Folder view (132:112): this folder's documents ── */
              <>
                <div className="fd-page-head">
                  <div>
                    <h1>{activeFolder.name}</h1>
                    <p>
                      {`${selected.name} / ${activeFolder.path} / ${folderDocs.length} document${
                        folderDocs.length === 1 ? '' : 's'
                      }`}
                    </p>
                  </div>
                  <div className="fd-head-actions">
                    {canShare && (
                      <button
                        className="fd-btn fd-sd-btn"
                        onClick={() =>
                          setShareFor({
                            cfId: targetCfId!,
                            scope: 'FOLDER',
                            folderId: activeFolder.id,
                            label: activeFolder.name,
                            clientName: selected.name,
                          })
                        }
                      >
                        <span aria-hidden="true">↗</span> Share link
                      </button>
                    )}
                    {canWrite && (
                      <button
                        className="fd-btn fd-btn-primary fd-sd-upload"
                        onClick={() => {
                          setUploadFolder(cfId ? activeFolder : null);
                          setUploadOpen(true);
                        }}
                      >
                        <Art name="upload.svg" />
                        <span>Upload documents</span>
                      </button>
                    )}
                  </div>
                </div>

                {canWrite && <button className="fd-btn fd-sd-btn" onClick={() => {
                  setNewFolderParent(activeFolder.id);
                  setNewFolderOpen(true);
                }}>+ New subfolder</button>}
                {(folders.data ?? []).some((folder) => folder.parentId === activeFolder.id) && (
                  <div className="fd-sd-docs-card">
                    <div className="fd-sd-docs-head"><h2>Subfolders</h2></div>
                    <div className="fd-sd-drillrows">
                      {(folders.data ?? []).filter((folder) => folder.parentId === activeFolder.id).map((folder) => (
                        <div key={folder.id} className="flex items-center justify-between gap-2 px-4 py-2">
                        <Link className="fd-sd-folder-link" to={`/files/${cfId}/folders/${folder.id}`}>
                          <span aria-hidden="true">▰</span> {folder.name}
                          {folder.folderKind === 'CATEGORY' && <span className="fd-sd-muted">Category</span>}
                        </Link>
                        {folderActions(folder)}
                        </div>
                      ))}
                    </div>
                  </div>
                )}

                <div className="fd-sd-docs-card">
                  <div className="fd-sd-docs-head">
                    <h2>Documents</h2>
                  </div>
                  {folders.isLoading || allDocs.isLoading ? (
                    <p className="fd-sd-empty">Loading documents…</p>
                  ) : folderDocs.length === 0 ? (
                    <p className="fd-sd-empty">
                      No documents in this folder yet — upload one to get started.
                    </p>
                  ) : (
                    <div className="fd-sd-drillrows">
                      {folderDocs.map((d) => (
                        <DocDrillRow
                          key={d.id}
                          cfId={targetCfId!}
                          doc={d}
                          clientName={selected.name}
                          canWrite={canWrite}
                          captureStatus={captureStatusByDoc[d.id]}
                          onShare={
                            canShare
                              ? () => {
                                  setSharePreset({ cfId: targetCfId!, docId: d.id });
                                  setShareOpen(true);
                                }
                              : undefined
                          }
                          onPreview={() => setPreviewDoc({ cfId: targetCfId!, doc: d })}
                          onDownload={() =>
                            void filesApi.download(targetCfId!, d.id, docDisplayName(d.originalName)).catch(() => undefined)
                          }
                          onMove={() =>
                            openDest('move', [
                              {
                                docId: d.id,
                                docName: docDisplayName(d.originalName),
                                clientFileId: targetCfId!,
                                clientName: selected.name,
                              },
                            ])
                          }
                          onHistory={() => setVersionsFor({ cfId: targetCfId!, doc: d })}
                          onRename={() => setRenaming(d)}
                          onRetention={() => setRetentionFor({ cfId: targetCfId!, doc: d })}
                          onDuplicate={() =>
                            openDest('copy', [
                              {
                                docId: d.id,
                                docName: docDisplayName(d.originalName),
                                clientFileId: targetCfId!,
                                clientName: selected.name,
                              },
                            ])
                          }
                          onDelete={() =>
                            deleteDoc({ doc: d, clientFileId: targetCfId!, clientName: selected.name })
                          }
                        />
                      ))}
                    </div>
                  )}
                </div>
              </>
            ) : (
              /* ── Client-file view (131:68): root documents + folder list ── */
              <>
                <div className="fd-page-head">
                  <div>
                    <h1>{selected.name}</h1>
                    <p>
                      {`Client file / ${folders.data?.length ?? 0} folder${
                        (folders.data?.length ?? 0) === 1 ? '' : 's'
                      } · ${rootDocs.length} root document${rootDocs.length === 1 ? '' : 's'}`}
                    </p>
                  </div>
                  <div className="fd-head-actions">
                    {canShare && targetCfId && (
                      <button
                        className="fd-btn fd-sd-btn"
                        onClick={() =>
                          setShareFor({
                            cfId: targetCfId,
                            scope: 'DOCUMENT',
                            documentId: null,
                            label: selected.name,
                            clientName: selected.name,
                          })
                        }
                      >
                        <span aria-hidden="true">↗</span> Share link
                      </button>
                    )}
                    {canWrite && (
                      <button
                        className="fd-btn fd-sd-btn"
                        onClick={() => {
                          setNewFolderParent(null);
                          setNewFolderOpen(true);
                        }}
                      >
                        + New folder
                      </button>
                    )}
                    {canWrite && (
                      <form
                        className="fd-inline-actions"
                        onSubmit={(event) => {
                          event.preventDefault();
                          const year = Number(financialYearInput);
                          if (Number.isInteger(year) && year >= 1900 && year <= 2200) financialYearMutation.mutate(year);
                        }}
                      >
                        <input
                          aria-label="Financial year start"
                          inputMode="numeric"
                          pattern="[0-9]{4}"
                          placeholder="Start year"
                          value={financialYearInput}
                          onChange={(event) => setFinancialYearInput(event.target.value)}
                          maxLength={4}
                        />
                        <button className="fd-btn fd-sd-btn" type="submit" disabled={financialYearMutation.isPending || financialYearInput.length !== 4}>
                          {financialYearMutation.isPending ? 'Creating…' : '+ Financial year'}
                        </button>
                      </form>
                    )}
                    {canWrite && (
                      <button
                        className="fd-btn fd-btn-primary fd-sd-upload"
                        onClick={() => {
                          setUploadFolder(null);
                          setUploadOpen(true);
                        }}
                      >
                        <Art name="upload.svg" />
                        <span>Upload documents</span>
                      </button>
                    )}
                  </div>
                </div>

                <div className="fd-sd-docs-card">
                  <div className="fd-sd-docs-head">
                    <h2>Documents in root</h2>
                  </div>
                  {allDocs.isLoading ? (
                    <p className="fd-sd-empty">Loading documents…</p>
                  ) : rootDocs.length === 0 ? (
                    <p className="fd-sd-empty">No documents in the root of this client file yet.</p>
                  ) : (
                    <div className="fd-sd-drillrows">
                      {rootDocs.map((d) => (
                        <DocDrillRow
                          key={d.id}
                          cfId={targetCfId!}
                          doc={d}
                          clientName={selected.name}
                          canWrite={canWrite}
                          captureStatus={captureStatusByDoc[d.id]}
                          onShare={
                            canShare
                              ? () => {
                                  setSharePreset({ cfId: targetCfId!, docId: d.id });
                                  setShareOpen(true);
                                }
                              : undefined
                          }
                          onPreview={() => setPreviewDoc({ cfId: targetCfId!, doc: d })}
                          onDownload={() =>
                            void filesApi.download(targetCfId!, d.id, docDisplayName(d.originalName)).catch(() => undefined)
                          }
                          onMove={() =>
                            openDest('move', [
                              {
                                docId: d.id,
                                docName: docDisplayName(d.originalName),
                                clientFileId: targetCfId!,
                                clientName: selected.name,
                              },
                            ])
                          }
                          onHistory={() => setVersionsFor({ cfId: targetCfId!, doc: d })}
                          onRename={() => setRenaming(d)}
                          onRetention={() => setRetentionFor({ cfId: targetCfId!, doc: d })}
                          onDuplicate={() =>
                            openDest('copy', [
                              {
                                docId: d.id,
                                docName: docDisplayName(d.originalName),
                                clientFileId: targetCfId!,
                                clientName: selected.name,
                              },
                            ])
                          }
                          onDelete={() =>
                            deleteDoc({ doc: d, clientFileId: targetCfId!, clientName: selected.name })
                          }
                        />
                      ))}
                    </div>
                  )}
                </div>

                <div className="fd-sd-docs-card">
                  <div className="fd-sd-docs-head">
                    <h2>Folders</h2>
                    <span className="fd-sd-muted">
                      {(folders.data ?? []).length} folder{(folders.data ?? []).length === 1 ? '' : 's'}
                    </span>
                  </div>
                  {folders.isLoading ? (
                    <p className="fd-sd-empty">Loading folders…</p>
                  ) : !folders.data || folders.data.length === 0 ? (
                    <p className="fd-sd-empty">No folders yet — create one to organise this client file.</p>
                  ) : (
                    <div className="fd-sd-drillrows">
                      {folders.data.map((f) => (
                        <div key={f.id} className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-2 pr-4">
                        <FolderDrillRow
                          key={f.id}
                          folder={f}
                          docCount={folderCounts.get(f.id) ?? 0}
                          onShare={
                            canShare
                              ? () => {
                                  setSharePreset({ cfId: cfId, folderId: f.id });
                                  setShareOpen(true);
                                }
                              : undefined
                          }
                          onOpen={() => navigate(`/files/${cfId}/folders/${f.id}`)}
                          draggable={canWrite && !!cfId}
                          isDragging={dragFolder?.folder.id === f.id}
                          dropValid={folderDropTarget === f.id && canDropFolderAt(f.id)}
                          dropInvalid={folderDropTarget === f.id && !canDropFolderAt(f.id)}
                          onDragStart={() => cfId && setDragFolder({ cfId, folder: f })}
                          onDragEnd={() => {
                            setDragFolder(null);
                            setFolderDropTarget(null);
                          }}
                          onDragOverFolder={() => setFolderDropTarget(f.id)}
                          onDropFolder={() => {
                            setFolderDropTarget(null);
                            if (!cfId || !dragFolder) return;
                            if (!canDropFolderAt(f.id)) return; // forbidden — drop is a no-op
                            setMoveConfirm({ cfId, folder: dragFolder.folder, dest: f.id, destName: f.name });
                            setDragFolder(null);
                          }}
                        />
                        {folderActions(f)}
                        </div>
                      ))}
                      {/* Root drop zone — visible only mid-drag; drop here to
                          move the folder back to the client-file root. */}
                      {dragFolder && cfId && canWrite && (
                        <div
                          className={`fd-sd-rootdrop ${folderDropTarget === 'root' ? 'is-active' : ''}`}
                          onDragOver={(e) => {
                            if (e.dataTransfer.types.includes('text/haawks-folder')) {
                              e.preventDefault();
                              e.dataTransfer.dropEffect = 'move';
                              setFolderDropTarget('root');
                            }
                          }}
                          onDrop={(e) => {
                            e.preventDefault();
                            setFolderDropTarget(null);
                            if (!cfId || !dragFolder) return;
                            setMoveConfirm({ cfId, folder: dragFolder.folder, dest: null, destName: null });
                            setDragFolder(null);
                          }}
                        >
                          <span aria-hidden="true">⊕</span> Drop here to move to root
                        </div>
                      )}
                    </div>
                  )}
                </div>
              </>
            )
          ) : (
            /* Unknown client file id (deleted / bad link). */
            <div className="fd-sd-docs-card">
              <p className="fd-sd-empty">
                {cfList.isLoading ? 'Loading client file…' : 'This client file no longer exists.'}
              </p>
            </div>
          )}
        </>
      ) : (
        /* ── Smart Drive landing (Figma 52:119): all client cards + docs ── */
        <>
          {/* ── Page head + action buttons (Figma 52:119) ── */}
          <div className="fd-page-head">
            <div>
              <h1>Smart Drive</h1>
              <p>Browse and search the documents your firm gives you access to.</p>
            </div>
            <div className="fd-head-actions">
              {/* The firm-wide Recycle bin page (sidebar "Recycle Bin" row) —
                  the button navigates there instead of opening a modal. */}
              <Link to="/recycle-bin" className="fd-btn fd-sd-btn">
                Recycle bin
              </Link>
              {canShare && (
                /* §10 v2: the combined share-link history moved to the Shared
                   Links sidebar page — the firm-wide aggregate (create, copy,
                   access logs, revoke). The per-document / per-folder share
                   buttons below still open the filtered per-item modal. */
                <Link to="/shared-links" className="fd-btn fd-sd-btn">
                  Shared links
                </Link>
              )}
              {canWrite && (
                <button
                  className="fd-btn fd-btn-primary fd-sd-upload"
                  onClick={() => {
                    setUploadFolder(null);
                    setUploadOpen(true);
                  }}
                >
                  <Art name="upload.svg" />
                  <span>Upload files</span>
                </button>
              )}
            </div>
          </div>

          {/* ── Search row + Browse clients (Figma 52:155 / 157:724) ── */}
          <div className="fd-sd-search">
            <div className="fd-sd-search-input">
              <Art name="search.svg" className="fd-sd-search-icon" />
              <input
                type="search"
                aria-label="Search by document name, client or content"
                placeholder="Search by document name, client or content"
                value={search}
                onChange={(e) => setSearch(e.target.value)}
              />
            </div>
            <select aria-label="Document source" value={sourceFilter} onChange={(e) => setSourceFilter(e.target.value)}>
              <option value="">All sources</option>
              <option value="upload">Upload</option>
              <option value="shared">Shared</option>
            </select>
            <Link to="/clients" className="fd-sd-browse">
              Browse clients
            </Link>
          </div>

          {/* ── Client folders card row (Figma 52:162/163-177) — each card
                 links OUT to that client file's page ── */}
          <p className="fd-sd-section-label">Client folders</p>
          {cfs.length === 0 ? (
            <p className="text-sm text-slate-500">
              {cfList.isLoading ? 'Loading client files…' : 'No client files yet — create one on the Clients tab.'}
            </p>
          ) : (
            <div className="fd-sd-folders">
              {cfs.map((c) => (
                <Link key={c.id} to={`/files/${c.id}`} className="fd-sd-folder-card">
                  <span className="fd-sd-folder-tile" aria-hidden="true">
                    <Art name="folder.svg" />
                  </span>
                  <span className="fd-sd-folder-name">{c.name}</span>
                </Link>
              ))}
            </div>
          )}

          {/* ── Documents card (Figma 52:178-224) + drive-v2 toolbar ── */}
          <div
            className={`fd-sd-docs-card fd-sd-dropzone ${dropActive ? 'is-drop-active' : ''}`}
            onDrop={canWrite && targetCfId ? handleDrop : undefined}
            onDragOver={canWrite && targetCfId ? handleDragOver : undefined}
            onDragLeave={canWrite && targetCfId ? handleDragLeave : undefined}
            aria-label="Documents"
          >
            <div className="fd-sd-docs-head">
              <h2>Documents</h2>
              <div className="fd-sd-docs-tools">
                {/* Drive v2 (V28): §7.2 status strip — click a status to filter. */}
                <div className="fd-sd-status-strip" role="tablist" aria-label="Document status">
                  <button
                    role="tab"
                    aria-selected={statusFilter === ''}
                    className={`fd-sd-status-pill ${statusFilter === '' ? 'is-on' : ''}`}
                    onClick={() => setStatusFilter('')}
                  >
                    All {rows.length ? `· ${rows.length}` : ''}
                  </button>
                  {DOCUMENT_STATUSES.map((s) => (
                    <button
                      key={s}
                      role="tab"
                      aria-selected={statusFilter === s}
                      className={`fd-sd-status-pill ${statusFilter === s ? 'is-on' : ''}`}
                      onClick={() => setStatusFilter(statusFilter === s ? '' : s)}
                    >
                      {statusLabel(s)} {statusCounts.get(s) ? `· ${statusCounts.get(s)}` : ''}
                    </button>
                  ))}
                </div>
                <div className="fd-sd-toolbar">
                  <button
                    className={`fd-sd-tool ${starredOnly ? 'is-on' : ''}`}
                    title="Show starred documents only"
                    aria-pressed={starredOnly}
                    onClick={() => setStarredOnly((v) => !v)}
                  >
                    ★ Starred
                  </button>
                  <label className="fd-sd-tool" title="Sort by date or name">
                    <select
                      aria-label="Sort by date or name"
                      value={sortBy}
                      onChange={(e) => setSortBy(e.target.value === 'name' ? 'name' : 'date')}
                    >
                      <option value="date">Date</option>
                      <option value="name">Name</option>
                    </select>
                  </label>
                  <button
                    className="fd-sd-tool"
                    aria-label={sortDir === 'asc' ? 'Ascending — click for descending' : 'Descending — click for ascending'}
                    onClick={() => setSortDir((d) => (d === 'asc' ? 'desc' : 'asc'))}
                  >
                    {sortDir === 'asc' ? '↑' : '↓'}
                  </button>
                  <div className="fd-sd-view-toggle" role="group" aria-label="View">
                    <button
                      className={`fd-sd-tool ${view === 'list' ? 'is-on' : ''}`}
                      aria-pressed={view === 'list'}
                      onClick={() => setView('list')}
                    >
                      ☰
                    </button>
                    <button
                      className={`fd-sd-tool ${view === 'grid' ? 'is-on' : ''}`}
                      aria-pressed={view === 'grid'}
                      onClick={() => setView('grid')}
                    >
                      ▦
                    </button>
                  </div>
                </div>
              </div>
            </div>

            {/* Drive v2 bulk bar — shows when one or more rows are ticked. */}
            {canWrite && selectedIds.size > 0 && (
              <div className="fd-sd-bulkbar" role="toolbar" aria-label="Selected documents">
                <span>
                  <strong>{selectedIds.size}</strong> selected
                </span>
                <button
                  className="fd-sd-bulkbtn"
                  disabled={!!bulkBusy}
                  onClick={() => openDestBulk('move')}
                  title="Move to a folder (or root)"
                >
                  Move
                </button>
                <button
                  className="fd-sd-bulkbtn"
                  disabled={!!bulkBusy}
                  onClick={() => openDestBulk('copy')}
                  title="Copy to a chosen destination (originals stay put)"
                >
                  Copy
                </button>
                <button
                  className="fd-sd-bulkbtn is-danger"
                  disabled={!!bulkBusy}
                  onClick={() => {
                    const rows = visibleRows.filter((row) => selectedIds.has(row.doc.id));
                    void stageRecycleConfirmation(
                      rows,
                      'Move to Recycle Bin?',
                      `${rows.length} document${rows.length === 1 ? '' : 's'}`,
                      () => runBulkDelete(),
                    );
                  }}
                >
                  Delete
                </button>
                <button className="fd-sd-bulkbtn" onClick={toggleSelectAll} aria-label="Toggle all visible">
                  {visibleRows.length > 0 && visibleRows.every((r) => selectedIds.has(r.doc.id)) ? 'Deselect all' : 'Select all'}
                </button>
                <button className="fd-sd-bulkbtn" onClick={() => setSelectedIds(new Set())}>
                  Clear
                </button>
                {bulkBusy && <span className="fd-sd-bulk-status">Working…</span>}
                {bulkResult && <span className={`fd-sd-bulk-status ${bulkResult.includes('failed') ? 'is-err' : ''}`}>{bulkResult}</span>}
              </div>
            )}

            {view === 'grid' ? (
              /* ── Drive v2 grid view: tiles with star + status + bulk tick ── */
              allDocs.isLoading && cfs.length > 0 ? (
                <p className="fd-sd-empty">Loading documents…</p>
              ) : visibleRows.length === 0 ? (
                <p className="fd-sd-empty">
                  {rows.length === 0 ? 'Nothing here yet — upload a document or add a folder.' : 'No documents match the current filters.'}
                </p>
              ) : (
                <div className="fd-sd-grid">
                  {visibleRows.map((row) => (
                    <div
                      key={row.doc.id}
                      className={`fd-sd-tile ${selectedIds.has(row.doc.id) ? 'is-selected' : ''}`}
                      draggable={canWrite}
                      onDragStart={(e) => e.dataTransfer.setData('text/haawks-doc', row.doc.id)}
                    >
                      <div className="fd-sd-tile-top">
                        {canWrite && (
                          <input
                            type="checkbox"
                            aria-label={`Select ${docDisplayName(row.doc.originalName)}`}
                            checked={selectedIds.has(row.doc.id)}
                            onChange={(e) => toggleSelect(row.doc.id, e.target.checked)}
                          />
                        )}
                        {canWrite && (
                          <button
                            className={`fd-sd-tile-star ${row.doc.starred ? 'is-on' : ''}`}
                            aria-label={row.doc.starred ? 'Remove from starred' : 'Star this document'}
                            onClick={() => toggleStar(row)}
                          >
                            {row.doc.starred ? '★' : '☆'}
                          </button>
                        )}
                      </div>
                      <button className="fd-sd-tile-name" onClick={() => setPreviewDoc({ cfId: row.clientFileId, doc: row.doc })}>
                        {docDisplayName(row.doc.originalName)}
                      </button>
                      <div className="fd-sd-tile-meta">
                        <Badge tone="default">{statusLabel(row.doc.status)}</Badge>
                        {row.doc.version > 1 && <Badge tone="info">v{row.doc.version}</Badge>}
                        {row.doc.retentionUntil && <Badge tone="warning">retention</Badge>}
                      </div>
                      <p className="fd-sd-tile-sub">
                        {row.clientName} · {fmtDate(row.doc.uploadedAt)}
                      </p>
                    </div>
                  ))}
                </div>
              )
            ) : (
            <div className="fd-sd-table-scroll">
              <table className={`fd-sd-table ${canWrite ? 'has-write' : 'read-only'}`}>
                <thead>
                  <tr>
                    {canWrite ? <th aria-label="Select" /> : null}
                    <th className="fd-sd-document-heading">Document</th>
                    {canWrite ? <th className="fd-sd-star-heading" aria-label="Starred" /> : null}
                    <th>Client</th>
                    <th>Status</th>
                    <th>Source</th>
                    <th>Last updated</th>
                    <th aria-hidden="true" />
                  </tr>
                </thead>
                <tbody>
                  {allDocs.isLoading && cfs.length > 0 ? (
                    <tr>
                      <td colSpan={canWrite ? 8 : 6} className="fd-sd-empty">
                        Loading documents…
                      </td>
                    </tr>
                  ) : visibleRows.length === 0 ? (
                    <tr>
                      <td colSpan={canWrite ? 8 : 6} className="fd-sd-empty">
                        {rows.length === 0 ? 'Nothing here yet — upload a document or add a folder.' : 'No documents match the current filters.'}
                      </td>
                    </tr>
                  ) : (
                    visibleRows.map((row) => (
                      <tr key={row.doc.id} className={selectedIds.has(row.doc.id) ? 'is-selected' : ''}>
                        {canWrite ? (
                          <td className="fd-sd-check">
                            <input
                              type="checkbox"
                              aria-label={`Select ${docDisplayName(row.doc.originalName)}`}
                              checked={selectedIds.has(row.doc.id)}
                              onChange={(e) => toggleSelect(row.doc.id, e.target.checked)}
                            />
                          </td>
                        ) : null}
                        <td>
                          <div className="fd-sd-doc-cell">
                            <span className="fd-sd-doc-tile" aria-hidden="true">
                              <Art name="document.svg" />
                            </span>
                            <button
                              className="fd-sd-doc-name"
                              title={docDisplayName(row.doc.originalName)}
                              onClick={() => setPreviewDoc({ cfId: row.clientFileId, doc: row.doc })}
                            >
                              {docDisplayName(row.doc.originalName)}
                            </button>
                            {row.doc.version > 1 && <Badge tone="info" className="ml-2">v{row.doc.version}</Badge>}
                            {row.doc.retentionUntil && <Badge tone="warning" className="ml-2">retention</Badge>}
                            <CaptureStatusBadge status={captureStatusByDoc[row.doc.id]} className="ml-2" />
                          </div>
                        </td>
                        {canWrite ? (
                          <td className="fd-sd-star-cell">
                            <button
                              className={`fd-sd-star ${row.doc.starred ? 'is-on' : ''}`}
                              aria-label={row.doc.starred ? 'Remove from starred' : 'Star this document'}
                              aria-pressed={!!row.doc.starred}
                              onClick={() => toggleStar(row)}
                            >
                              {row.doc.starred ? '★' : '☆'}
                            </button>
                          </td>
                        ) : null}
                        <td className="fd-sd-muted">{row.clientName}</td>
                        <td>
                          {canWrite ? (
                            <select
                              aria-label={`Status of ${docDisplayName(row.doc.originalName)}`}
                              className="fd-sd-status-select"
                              value={row.doc.status ?? 'REQUESTED'}
                              onChange={(e) => setStatus(row, e.target.value as DocumentStatus)}
                            >
                              {DOCUMENT_STATUSES.map((s) => (
                                <option key={s} value={s}>
                                  {statusLabel(s)}
                                </option>
                              ))}
                            </select>
                          ) : (
                            <Badge tone="default">{statusLabel(row.doc.status)}</Badge>
                          )}
                        </td>
                        <td className="fd-sd-muted">{row.doc.uploadedBy ? 'Upload' : 'Shared'}</td>
                        <td className="fd-sd-muted">{fmtDate(row.doc.uploadedAt)}</td>
                        <td className="fd-sd-actions">
                          <DocRowMenu
                            row={row}
                            canWrite={canWrite}
                            onShare={
                              canShare
                                ? () => {
                                    setSharePreset({ cfId: row.clientFileId, docId: row.doc.id });
                                    setShareOpen(true);
                                  }
                                : undefined
                            }
                            onDownload={() => downloadDoc(row)}
                            onMove={() =>
                              openDest('move', [
                                {
                                  docId: row.doc.id,
                                  docName: docDisplayName(row.doc.originalName),
                                  clientFileId: row.clientFileId,
                                  clientName: row.clientName,
                                },
                              ])
                            }
                            onHistory={() => setVersionsFor({ cfId: row.clientFileId, doc: row.doc })}
                            onRename={() => setRenaming(row.doc)}
                            onRetention={() => setRetentionFor({ cfId: row.clientFileId, doc: row.doc })}
                            onDuplicate={() =>
                              openDest('copy', [
                                {
                                  docId: row.doc.id,
                                  docName: docDisplayName(row.doc.originalName),
                                  clientFileId: row.clientFileId,
                                  clientName: row.clientName,
                                },
                              ])
                            }
                            onDelete={() => deleteDoc(row)}
                          />
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
            )}

            {allDocs.error ? <p className="text-sm text-red-600">{apiErrorDetail(allDocs.error)}</p> : null}
          </div>
        </>
      )}

      {docError && (
        <p className="text-sm text-red-600" role="alert">
          {docError}
          <button className="ml-2 text-xs underline" onClick={() => setDocError(null)}>
            dismiss
          </button>
        </p>
      )}

      {/* ── Modals ── */}
      {dialog}
      <SelectFilesModal
        live
        open={uploadOpen}
        onClose={() => {
          setUploadOpen(false);
          setUploadFolder(null);
          setPendingUpload(null);
          setUploadError(null);
        }}
        context={cfId && selected
          ? `${selected.name}${uploadFolder ? ` / ${uploadFolder.name}` : ''}`
          : 'General Inbox Tray'}
        completeNote={!cfId
          ? 'The document stays in the General Inbox Tray while it is processed and reviewed, then moves to its assigned client folder.'
          : undefined}
        onFilesSelected={(files) => {
          const folderId = uploadFolder?.id ?? null;
          const clientFileId = cfId ?? null;
          setPendingUpload({ files, folderId, clientFileId });
          uploadMut.mutate({ files, folderId, clientFileId });
        }}
        onRetry={() => {
          if (pendingUpload && !uploadMut.isPending) {
            uploadMut.mutate(pendingUpload);
          }
        }}
        uploadState={uploadState}
      />
      {(targetCfId || sharePreset) && (
        <ShareLinksModal
          cfId={sharePreset?.cfId ?? targetCfId!}
          open={shareOpen}
          presetDocId={sharePreset?.docId}
          presetFolderId={sharePreset?.folderId}
          onClose={() => {
            setShareOpen(false);
            setSharePreset(null);
          }}
        />
      )}
      {/* File Explorer destination browser — single + bulk Move/Copy share it. */}
      {destOp && (
        <FolderDestinationBrowser
          mode={destOp.mode}
          docs={destOp.docs}
          busy={destBusy}
          error={destError}
          onConfirm={(dest) => void runDest(dest)}
          onClose={() => {
            setDestOp(null);
            setDestError(null);
          }}
        />
      )}
      {recycleFor && (
        <ConfirmRecycleModal
          title={recycleFor.title}
          subject={recycleFor.subject}
          lines={recycleFor.lines}
          onConfirm={async () => {
            await recycleFor.onConfirm();
            setRecycleFor(null);
          }}
          onClose={() => setRecycleFor(null)}
        />
      )}
      {versionsFor && (
        <VersionsModal cfId={versionsFor.cfId} documentId={versionsFor.doc.id} onClose={() => setVersionsFor(null)} />
      )}
      {renaming && (
        <RenameModal document={renaming} onClose={() => setRenaming(null)} onDone={refetch} />
      )}
      {retentionFor && (
        <RetentionModal
          cfId={retentionFor.cfId}
          documentId={retentionFor.doc.id}
          doc={retentionFor.doc}
          onClose={() => setRetentionFor(null)}
          onDone={refetch}
        />
      )}
      {renamingFolder && (
        <RenameFolderModal
          cfId={renamingFolder.cfId}
          folder={renamingFolder.folder}
          onClose={() => setRenamingFolder(null)}
          onDone={refetch}
        />
      )}
      {movingFolder && (
        <MoveFolderModal
          cfId={movingFolder.cfId}
          folder={movingFolder.folder}
          folders={movingFolder.cfId === targetCfId ? (folders.data ?? []) : []}
          onClose={() => setMovingFolder(null)}
          onDone={refetch}
        />
      )}
      {moveConfirm && (
        <MoveFolderConfirmModal
          cfId={moveConfirm.cfId}
          folder={moveConfirm.folder}
          dest={moveConfirm.dest}
          destName={moveConfirm.destName}
          onClose={() => setMoveConfirm(null)}
          onDone={refetch}
        />
      )}
      {newFolderOpen && targetCfId && (
        <NewFolderModal
          cfId={targetCfId}
          parentId={newFolderParent ?? undefined}
          folders={folders.data ?? []}
          onClose={() => setNewFolderOpen(false)}
          onDone={refetch}
        />
      )}

      {/* ── Create share link (Figma 135:167 / 135:207) ── */}
      {shareFor && (
        <CreateShareLinkModal
          cfId={shareFor.cfId}
          target={shareFor}
          onClose={() => setShareFor(null)}
        />
      )}

      {/* ── In-app preview workspace (Week 3 FR-05) ── */}
      {previewDoc && (
        <DocumentPreviewWorkspace
          cfId={previewDoc.cfId}
          doc={previewDoc.doc}
          clientName={
            (allDocs.data ?? []).find((r) => r.doc.id === previewDoc.doc.id)?.clientName ??
            (selected ? selected.name : 'Client file')
          }
          folderPath={
            previewDoc.doc.folderId
              ? (folders.data ?? []).find((f) => f.id === previewDoc.doc.folderId)?.path ?? null
              : null
          }
          onClose={() => setPreviewDoc(null)}
        />
      )}
    </div>
  );
}
