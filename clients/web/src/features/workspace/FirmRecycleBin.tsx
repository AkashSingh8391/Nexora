import { useEffect, useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useAuthStore } from '../auth/store';
import {
  filesApi,
  type PurgeAllResponse,
  type RecycleBinItem,
  type RestoreAllResponse,
} from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';
import { docDisplayName } from '../files/components/shared';
import { ConfirmModal, useToast } from '../../components/ui';
import { Art } from '../onboarding/Onboarding';
import './firm-dashboard.css';

/**
 * Firm-level Recycle Bin — the aggregate of every soft-deleted document the
 * caller can read across the firm's client files (GET /api/v1/recycle-bin).
 * Styled from the Figma "Recycle bin and recovery" section, updated frame
 * 144:273 "Sprint 3 — Recycle Bin · Deleted Items":
 *  - "← Smart Drive" back pill + the "Recycle bin" head,
 *  - head actions: the "Sort by" control, a purple "Restore all" and a
 *    maroon "Delete all" (both selection-aware),
 *  - a white panel with a lavender column-header strip (select-all
 *    checkbox · File & original folder · Deleted by · Deleted on ·
 *    Recover by · Actions),
 *  - rows with a selection checkbox + per-row Restore (purple) / View hold
 *    (lavender) actions,
 *  - bulk restore/purge via POST /recycle-bin/restore-all + /purge-all
 *    (selection-scoped; retention + write grants still skip on the
 *    backend), outcomes as screen-level toasts — the app's notification
 *    surface, not an in-page strip.
 *
 *  - Sorting: deletedDate (default, newest-first) / name / clientName /
 *    deletedBy, each A–Z (ASC) or Z–A (DESC) — paged + sorted server-side.
 *  - Per-row restore (POST .../documents/{id}/restore) is staged through
 *    the "Restore this document?" dialog (Figma 153:735); retention-held
 *    rows show "On hold" + a View hold expander instead.
 *  - "Recover by" = deleted date + the firm's recovery window.
 */

type SortBy = 'deletedDate' | 'name' | 'clientName' | 'deletedBy';
const DEFAULT_RECOVERY_DAYS = 30; // matches the server's firm default

/** The column headers, in Figma 144:273 order: File & original folder,
 *  Deleted by, Deleted on, Recover by (static). Clicking the three
 *  sortable ones mirrors the "Sort by" control; "Recover by" is a
 *  computed column (deleted date + the firm's recovery window). */
const HEADERS: Array<{ label: string; sort?: SortBy }> = [
  { label: 'File & original folder', sort: 'name' },
  { label: 'Deleted by', sort: 'deletedBy' },
  { label: 'Deleted on', sort: 'deletedDate' },
  { label: 'Recover by' },
];

/** The "Sort by" options — one per (column × direction) pair, in sync
 *  with the column-header sort arrows (shared sortBy/direction state). */
type SortOption = { value: string; label: string; key: SortBy; dir: 'ASC' | 'DESC' };
const SORT_OPTIONS: SortOption[] = [
  { value: 'deletedDate-DESC', label: 'Deleted Date – Newest', key: 'deletedDate', dir: 'DESC' },
  { value: 'deletedDate-ASC', label: 'Deleted Date – Oldest', key: 'deletedDate', dir: 'ASC' },
  { value: 'name-ASC', label: 'Document Name – A to Z', key: 'name', dir: 'ASC' },
  { value: 'name-DESC', label: 'Document Name – Z to A', key: 'name', dir: 'DESC' },
  { value: 'clientName-ASC', label: 'Client Name – A to Z', key: 'clientName', dir: 'ASC' },
  { value: 'clientName-DESC', label: 'Client Name – Z to A', key: 'clientName', dir: 'DESC' },
  { value: 'deletedBy-ASC', label: 'Deleted By – A to Z', key: 'deletedBy', dir: 'ASC' },
  { value: 'deletedBy-DESC', label: 'Deleted By – Z to A', key: 'deletedBy', dir: 'DESC' },
];

export function FirmRecycleBin({ preview = false }: { preview?: boolean }) {
  const qc = useQueryClient();
  const toast = useToast();
  const can = useAuthStore((s) => s.hasPermission);
  const canWrite = !preview && can('client_file:write');

  const [sortBy, setSortBy] = useState<SortBy>('deletedDate');
  const [direction, setDirection] = useState<'ASC' | 'DESC'>('DESC'); // default: Deleted Date – Newest
  const [page, setPage] = useState(0);
  /** Document ids ticked via the row / select-all checkboxes — scopes the
   *  bulk "Restore all" / "Delete all" actions. Empty = the whole bin. */
  const [selected, setSelected] = useState<Set<string>>(new Set());
  /** Which bulk action's confirm dialog is open. */
  const [bulkConfirm, setBulkConfirm] = useState<'restore' | 'delete' | null>(null);
  const [selectedConfirm, setSelectedConfirm] = useState<{
    documentIds: string[];
  } | null>(null);
  /** The item staged for a single restore — the "Restore this document?"
   *  dialog (Figma 153:735). The API call only fires on confirm. */
  const [restoreTarget, setRestoreTarget] = useState<RecycleBinItem | null>(null);
  /** Which retention-held row has its "View hold" expander open. */
  const [holdOpenId, setHoldOpenId] = useState<string | null>(null);
  const [view, setView] = useState<'list' | 'grid'>('list');

  const bin = useQuery({
    queryKey: ['recycle-bin', sortBy, direction, page],
    enabled: !preview,
    queryFn: () => filesApi.firmRecycleBin({ page, size: 20, sortBy, sortDirection: direction }),
  });
  /** The firm's recovery window — the "Recover by" column is the deleted
   *  date + this many days (Figma 144:273). */
  const settings = useQuery({
    queryKey: ['firm-settings'],
    enabled: !preview,
    queryFn: () => filesApi.firmSettings(),
    staleTime: 5 * 60_000,
  });
  const recoveryDays = settings.data?.recycleBinRecoveryDays ?? DEFAULT_RECOVERY_DAYS;

  /** Invalidate the bin + the live views a restore re-appears in. */
  function refetchAll() {
    void qc.invalidateQueries({ queryKey: ['recycle-bin'] });
    void qc.invalidateQueries({ queryKey: ['client-files'] });
    void qc.invalidateQueries({ queryKey: ['client-files', 'all-documents'] });
  }

  /** Selection passed to a bulk op: the ticked ids, or undefined = "the
   *  whole bin" (the backend treats an empty selection as all items). */
  const selectedIds = () => (selected.size > 0 ? [...selected] : undefined);

  const restoreMut = useMutation({
    mutationFn: (item: RecycleBinItem) => filesApi.restoreDocument(item.clientFileId, item.documentId),
    onSuccess: (resp, item) => {
      setRestoreTarget(null);
      setSelected((s) => {
        const next = new Set(s);
        next.delete(item.documentId);
        return next;
      });
      refetchAll();
      toast.push('success', `Restored "${docDisplayName(resp.originalName)}" to its original folder.`);
    },
    onError: (e: unknown) => {
      setRestoreTarget(null);
      toast.push('error', apiErrorDetail(e));
    },
  });

  /** "Restore all" (Figma head action, 763:719): every restorable item in
   *  the bin — or just the ticked selection. */
  const restoreAllMut = useMutation({
    mutationFn: () => filesApi.restoreAllRecycleBin(selectedIds()),
    onSuccess: (res: RestoreAllResponse) => {
      setBulkConfirm(null);
      setSelected(new Set());
      refetchAll();
      toast.push(
        'success',
        restoreAllSummary(res, selected.size > 0 ? selected.size : (bin.data?.totalElements ?? 0))
      );
    },
    onError: (e: unknown) => {
      setBulkConfirm(null);
      toast.push('error', apiErrorDetail(e));
    },
  });

  /** "Delete all" (Figma head action, 763:723): purge-all, scoped to the
   *  selection when rows are ticked. */
  const purgeAllMut = useMutation({
    mutationFn: () => filesApi.purgeAllRecycleBin(selectedIds()),
    onSuccess: (res: PurgeAllResponse) => {
      setBulkConfirm(null);
      setSelected(new Set());
      refetchAll();
      if (res.purged > 0 && res.skippedRetention === 0 && res.skippedNoWriteAccess === 0 && res.skippedRecoveryWindow === 0) {
        toast.push('success', `Purged ${res.purged} item${res.purged === 1 ? '' : 's'} from the recycle bin.`);
      } else {
        toast.push('info', purgeSummary(res));
      }
    },
    onError: (e: unknown) => {
      setBulkConfirm(null);
      toast.push('error', apiErrorDetail(e));
    },
  });

  const restoreSelectedMut = useMutation({
    mutationFn: (documentIds: string[]) => filesApi.restoreAllRecycleBin(documentIds),
    onSuccess: (res: RestoreAllResponse, documentIds) => {
      setSelectedConfirm(null);
      setSelected(new Set());
      refetchAll();
      toast.push('success', restoreAllSummary(res, documentIds.length, 'Restore selected'));
    },
    onError: (e: unknown) => {
      setSelectedConfirm(null);
      toast.push('error', apiErrorDetail(e));
    },
  });

  const purgeSelectedMut = useMutation({
    mutationFn: (documentIds: string[]) => filesApi.purgeAllRecycleBin(documentIds),
    onSuccess: (res: PurgeAllResponse, documentIds) => {
      setBulkConfirm(null);
      setSelectedConfirm(null);
      setSelected(new Set());
      refetchAll();
      if (res.purged > 0 && res.skippedRetention === 0 && res.skippedNoWriteAccess === 0 && res.skippedRecoveryWindow === 0) {
        toast.push('success', `Purged ${res.purged} selected item${res.purged === 1 ? '' : 's'} from the recycle bin.`);
      } else {
        toast.push('info', purgeSummary(res, `Delete selected (${documentIds.length} selected)`));
      }
    },
    onError: (e: unknown) => {
      setBulkConfirm(null);
      setSelectedConfirm(null);
      toast.push('error', apiErrorDetail(e));
    },
  });

  function toggleSort(key: SortBy) {
    if (key === sortBy) {
      setDirection((d) => (d === 'DESC' ? 'ASC' : 'DESC'));
    } else {
      setSortBy(key);
      setDirection(key === 'deletedDate' ? 'DESC' : 'ASC'); // date newest-first; names A–Z
    }
    setPage(0);
  }

  /** "Sort by" dropdown — selects an explicit column + direction pair.
   *  Same shared state as the header arrows, so the two never disagree. */
  function onSortOption(value: string) {
    const opt = SORT_OPTIONS.find((o) => o.value === value);
    if (!opt) return;
    setSortBy(opt.key);
    setDirection(opt.dir);
    setPage(0);
  }

  function toggleOne(id: string) {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }
  const items = bin.data?.items ?? [];
  const allOnPageSelected = items.length > 0 && items.every((i) => selected.has(i.documentId));
  const someOnPageSelected = items.some((i) => selected.has(i.documentId));
  function toggleAll() {
    setSelected((prev) => {
      const next = new Set(prev);
      if (allOnPageSelected) {
        items.forEach((i) => next.delete(i.documentId));
      } else {
        items.forEach((i) => next.add(i.documentId));
      }
      return next;
    });
  }

  /** "Recover by" = deleted date + the firm's recovery window; active
   *  retention-held rows show the hold end date instead. */
  function recoverBy(item: RecycleBinItem): { label: string; held: boolean } {
    const now = Date.now();
    if (item.retentionUntil && new Date(item.retentionUntil).getTime() > now) {
      return { label: `On hold until ${fmtDate(item.retentionUntil)}`, held: true };
    }
    const d = new Date(new Date(item.deletedAt).getTime() + recoveryDays * 24 * 60 * 60 * 1000);
    return { label: fmtDate(d.toISOString()), held: false };
  }

  const bulkBusy =
    restoreAllMut.isPending || purgeAllMut.isPending || restoreSelectedMut.isPending || purgeSelectedMut.isPending;
  const selCount = selected.size;

  return (
    <div className="fd fd-rb">
      {/* Figma 144:274: the lavender "← Smart Drive" back pill. */}
      <div className="fd-rb-backrow">
        <Link to="/files" className="fd-rb-backpill">
          ←&nbsp;&nbsp;Smart Drive
        </Link>
      </div>

      <div className="fd-page-head">
        <div>
          <h1>Recycle bin</h1>
          <p>Recover deleted items to their original folders.</p>
        </div>
        {/* The bulk actions share the first row with the view toggle; sorting
            stays on the row below, aligned under the bulk actions. */}
        <div className="fd-rb-head-actions">
          <div className="fd-rb-view-toggle" role="group" aria-label="Recycle bin layout">
            <button type="button" aria-pressed={view === 'list'} className={view === 'list' ? 'is-active' : ''} onClick={() => setView('list')}>☰ List</button>
            <button type="button" aria-pressed={view === 'grid'} className={view === 'grid' ? 'is-active' : ''} onClick={() => setView('grid')}>▦ Grid</button>
          </div>
          {canWrite && bin.data && bin.data.totalElements > 0 ? (
            <div className="fd-rb-actionrow">
              {/* Figma 763:719 — "Restore all": purple, back to the
                  original folders. Scopes to the ticked selection. */}
              <button
                type="button"
                className="fd-rb-restoreall"
                disabled={bulkBusy}
                onClick={() => setBulkConfirm('restore')}
              >
                {restoreAllMut.isPending ? 'Restoring…' : 'Restore all'}
              </button>
              {/* Figma 763:723 — "Delete all": maroon destructive. Same
                  retention / write-grant skip rules as before. */}
              <button
                type="button"
                className="fd-rb-deleteall"
                disabled={bulkBusy}
                onClick={() => setBulkConfirm('delete')}
              >
                {purgeAllMut.isPending ? 'Deleting…' : 'Delete all'}
              </button>
            </div>
          ) : null}
          {!preview && (
            <label className="fd-rb-sortlabel">
              <span>Sort by</span>
              <select
                className="fd-rb-sortselect"
                value={`${sortBy}-${direction}`}
                onChange={(e) => onSortOption(e.target.value)}
                aria-label="Sort recycle bin"
              >
                {SORT_OPTIONS.map((o) => (
                  <option key={o.value} value={o.value}>
                    {o.label}
                  </option>
                ))}
              </select>
            </label>
          )}
        </div>
      </div>

      {!preview && bin.isPending ? (
        <div className="fd-rb-panel p-5" role="status" aria-label="Loading deleted items">
          <span className="sr-only">Loading deleted items...</span>
          {[1,2,3,4].map(i => <div key={i} className="my-4 h-9 rounded-lg bg-slate-100 motion-safe:animate-pulse" />)}
        </div>
      ) : bin.isError ? (
        <div className={`fd-rb-panel ${view === 'grid' ? 'is-grid' : ''}`}>
          <div className="fd-rb-empty">
            <h3>Couldn't load the recycle bin</h3>
            <p>{apiErrorDetail(bin.error)}</p>
          </div>
        </div>
      ) : items.length === 0 ? (
        <div className={`fd-rb-panel ${view === 'grid' ? 'is-grid' : ''}`}>
          <div className="fd-rb-panel-head">
            <h2>Deleted items (0)</h2>
          </div>
          <div className="fd-rb-empty">
            <span className="fd-rb-empty-icon" aria-hidden="true">
              <Art name="recycle.svg" />
            </span>
            <h3>Recycle bin is empty</h3>
            <p>Deleted files are held here before final disposal. Nothing to restore yet.</p>
          </div>
        </div>
      ) : (
        <div className={`fd-rb-panel ${view === 'grid' ? 'is-grid' : ''}`}>
          <div className="fd-rb-panel-head">
            <h2>Deleted items ({bin.data?.totalElements ?? items.length})</h2>
            {canWrite && selCount > 0 ? (
              <div className="fd-rb-selected-actions">
                <button
                  type="button"
                  className="fd-rb-selected-restore"
                  disabled={bulkBusy}
                  onClick={() => setSelectedConfirm({ documentIds: [...selected] })}
                >
                  Restore Selected
                </button>
                <button
                  type="button"
                  className="fd-rb-selected-delete"
                  disabled={bulkBusy}
                  onClick={() => setBulkConfirm('delete')}
                >
                  Delete Selected
                </button>
              </div>
            ) : null}
          </div>
          {/* Column header row (Figma 144:280 / 764:790): lavender strip
              with the select-all checkbox, 4 columns + the action. */}
          {view === 'list' && <div className="fd-rb-thead">
            <input
              type="checkbox"
              className="fd-rb-check"
              checked={allOnPageSelected}
              ref={(el) => {
                if (el) el.indeterminate = someOnPageSelected && !allOnPageSelected;
              }}
              onChange={toggleAll}
              aria-label="Select all deleted items"
            />
            {HEADERS.map((h) => {
              const active = h.sort === sortBy;
              const arrow = active ? (direction === 'DESC' ? '↓' : '↑') : '';
              return h.sort ? (
                <button
                  key={h.label}
                  type="button"
                  className={`fd-rb-th ${active ? 'is-active' : ''}`}
                  onClick={() => toggleSort(h.sort!)}
                >
                  {h.label} <span aria-hidden="true">{arrow}</span>
                </button>
              ) : (
                <span key={h.label} className="fd-rb-th fd-rb-th-static">
                  {h.label}
                </span>
              );
            })}
            <span className="fd-rb-th fd-rb-th-static fd-rb-th-action">Actions</span>
          </div>}

          <div className="fd-rb-items">
          {items.map((d) => {
            const rb = recoverBy(d);
            return (
              <div key={d.documentId} className="fd-rb-grid-item">
                <div className="fd-rb-row">
                  <div className="fd-rb-cell fd-rb-cell-check">
                    <input
                      type="checkbox"
                      className="fd-rb-check"
                      checked={selected.has(d.documentId)}
                      onChange={() => toggleOne(d.documentId)}
                      aria-label={`Select ${docDisplayName(d.originalName)}`}
                    />
                  </div>
                  <div className="fd-rb-cell fd-rb-cell-name">
                    <span className="fd-rb-doc-name">{docDisplayName(d.originalName)}</span>
                    <span className="fd-rb-doc-path">
                      {[d.clientName, d.clientFileName].filter(Boolean).join(' / ') || '—'}
                    </span>
                  </div>
                  <div className="fd-rb-cell fd-rb-cell-by">{d.deletedByName}</div>
                  <div className="fd-rb-cell fd-rb-cell-date">{fmtDate(d.deletedAt)}</div>
                  <div className={`fd-rb-cell fd-rb-cell-date ${rb.held ? 'is-held' : ''}`}>{rb.label}</div>
                  <div className="fd-rb-cell fd-rb-cell-action">
                    {canWrite && !rb.held ? (
                      <button type="button" className="fd-rb-restore" onClick={() => setRestoreTarget(d)}>
                        Restore
                      </button>
                    ) : null}
                    {rb.held ? (
                      <button
                        type="button"
                        className="fd-rb-viewhold"
                        onClick={() => setHoldOpenId((id) => (id === d.documentId ? null : d.documentId))}
                        aria-expanded={holdOpenId === d.documentId}
                      >
                        View hold
                      </button>
                    ) : null}
                  </div>
                </div>
                {/* "View hold" expander: the retention window details. */}
                {rb.held && holdOpenId === d.documentId && (
                  <div className="fd-rb-holdline" role="note">
                    Held until {fmtDate(d.retentionUntil ?? null)} — restore and purge are refused
                    while the hold is active.
                  </div>
                )}
              </div>
            );
          })}
          </div>

          {bin.data && (bin.data.totalPages > 1 || bin.data.page > 0) && (
            <div className="fd-rb-pager">
              <button type="button" className="fd-rb-pager-btn" disabled={!bin.data.hasPrevious} onClick={() => setPage((p) => p - 1)}>
                Previous
              </button>
              <span className="fd-rb-pager-meta">
                Page {bin.data.page + 1} of {bin.data.totalPages || 1} · {bin.data.totalElements} items
                {selCount > 0 ? ` · ${selCount} selected` : ''}
              </span>
              <button type="button" className="fd-rb-pager-btn" disabled={!bin.data.hasNext} onClick={() => setPage((p) => p + 1)}>
                Next
              </button>
            </div>
          )}
        </div>
      )}

      {/* "Restore all" confirm. Selection-aware. */}
      <ConfirmModal
        open={bulkConfirm !== null}
        onClose={() => setBulkConfirm(null)}
        onConfirm={() => {
          if (bulkConfirm === 'delete') {
            if (selCount > 0) purgeSelectedMut.mutate([...selected]);
            else purgeAllMut.mutate();
          } else {
            void restoreAllMut.mutate();
          }
        }}
        title={bulkConfirm === 'delete'
          ? `Permanently delete ${selCount > 0 ? 'selected items' : 'all items'}?`
          : `Restore ${selCount > 0 ? 'selected items' : 'all items'}?`}
        body={bulkConfirm === 'delete'
          ? `This permanently removes ${selCount > 0 ? `${selCount} selected item${selCount === 1 ? '' : 's'}` : `all ${bin.data?.totalElements ?? 0} items`} from the recycle bin. Items under retention or within the recovery window will be skipped.`
          : selCount > 0
            ? `Restores the ${selCount} selected item${selCount === 1 ? '' : 's'} to their original folders. Retention-protected and non-writable items are skipped, never forced.`
            : `Restores every item in your recycle bin (currently ${bin.data?.totalElements ?? 0}) back to its original folder. Retention-protected and non-writable items are skipped, never forced.`}
        confirmLabel={bulkConfirm === 'delete'
          ? (bulkBusy ? 'Deleting…' : 'Delete permanently')
          : (restoreAllMut.isPending ? 'Restoring…' : 'Restore all')}
        typeToConfirm={bulkConfirm === 'delete' ? 'PURGE' : undefined}
        confirmClassName={bulkConfirm === 'delete' ? 'fd-rb-confirm-delete' : ''}
      />

      <ConfirmModal
        open={selectedConfirm !== null}
        onClose={() => setSelectedConfirm(null)}
        onConfirm={() => selectedConfirm && restoreSelectedMut.mutate(selectedConfirm.documentIds)}
        title={`Restore ${selectedConfirm?.documentIds.length ?? 0} selected item${
          selectedConfirm?.documentIds.length === 1 ? '' : 's'
        }?`}
        body="Restores only the selected items to their original folders. Retention-protected and non-writable items are skipped, never forced."
        confirmLabel={restoreSelectedMut.isPending ? 'Restoring…' : 'Restore Selected'}
      />

      {/* Figma 153:735 — "Restore this document?" confirm dialog. The API
          call only fires when the user confirms here. */}
      {restoreTarget && (
        <RestoreConfirmModal
          item={restoreTarget}
          busy={restoreMut.isPending && restoreMut.variables?.documentId === restoreTarget.documentId}
          onConfirm={() => restoreMut.mutate(restoreTarget)}
          onClose={() => setRestoreTarget(null)}
        />
      )}
    </div>
  );
}

/** Single-restore outcome wording (screen-level toast). */
function restoreAllSummary(r: RestoreAllResponse, targetCount: number, label = 'Restore all'): string {
  const parts: string[] = [];
  parts.push(r.restored > 0 ? `restored ${r.restored}` : 'nothing restored');
  if (r.skippedRetention > 0) parts.push(`${r.skippedRetention} skipped (under retention)`);
  if (r.skippedNoWriteAccess > 0) parts.push(`${r.skippedNoWriteAccess} skipped (no write access)`);
  return `${label}: ${parts.join(', ')} (of ${targetCount} targeted).`;
}

function purgeSummary(r: PurgeAllResponse, label = 'Delete all'): string {
  const parts: string[] = [];
  parts.push(r.purged > 0 ? `purged ${r.purged}` : 'nothing purged');
  if (r.skippedRetention > 0) parts.push(`${r.skippedRetention} skipped (under retention)`);
  if (r.skippedNoWriteAccess > 0) parts.push(`${r.skippedNoWriteAccess} skipped (no write access)`);
  if (r.skippedRecoveryWindow > 0) parts.push(`${r.skippedRecoveryWindow} skipped (recovery window active)`);
  return `${label}: ${parts.join(', ')}.`;
}

function fmtDate(iso: string | null | undefined): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleDateString('en-GB', { day: '2-digit', month: 'short', year: 'numeric' });
}

// ── Restore confirmation (Figma 153:735 "Sprint 3 — Restore VAT return Q3") ─

/**
 * Figma "Sprint 3 — Restore VAT return Q3" (153:735): a 493×279 white r14
 * firm dialog. 24px "Restore this document?" title, a 16px helper line,
 * the item's original folder path in 17px bold, and a right-aligned
 * Cancel (#f2eff7, #644698 text) + purple "Restore file" (#6946ae) button
 * row (44h r9). Escape / overlay click cancels; the restore API call only
 * fires on confirm, and the dialog closes itself on success (the mutation's
 * onSuccess clears [restoreTarget]).
 */
function RestoreConfirmModal({
  item,
  busy,
  onConfirm,
  onClose,
}: {
  item: RecycleBinItem;
  busy: boolean;
  onConfirm: () => void;
  onClose: () => void;
}) {
  const dialogRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    dialogRef.current?.focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const path = [item.clientName, item.clientFileName].filter(Boolean).join(' / ');

  return (
    <div
      className="fd-overlay"
      role="presentation"
      onClick={(e) => {
        // Clicks on the backdrop (not the card) cancel the restore.
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        ref={dialogRef}
        tabIndex={-1}
        className="fd-rb-restore-dialog"
        role="dialog"
        aria-modal="true"
        aria-label="Restore this document?"
      >
        <h3>Restore this document?</h3>
        <p className="fd-rb-restore-name">{docDisplayName(item.originalName)}</p>
        <p className="fd-rb-restore-line">The file will return to its original folder.</p>
        <p className="fd-rb-restore-path">{path || '—'}</p>
        <div className="fd-rb-restore-actions">
          <button type="button" className="fd-dialog-btn" onClick={onClose}>
            Cancel
          </button>
          <button type="button" className="fd-rb-restore-confirm" disabled={busy} onClick={onConfirm}>
            {busy ? 'Restoring…' : 'Restore file'}
          </button>
        </div>
      </div>
    </div>
  );
}
