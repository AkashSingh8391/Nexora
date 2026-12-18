/**
 * File Explorer-style destination browser for document Move/Copy (Smart Drive,
 * spec §2/§10). One reusable component serves single + bulk Move and single +
 * bulk Copy — no separate folder-selection logic (spec §12).
 *
 *  - Every accessible client file is listed (the caller's grants — staff only
 *    ever see their assigned clients; other firms' data is invisible).
 *  - Each client expands into its FULL folder/subfolder hierarchy, loaded
 *    live from `GET /client-files/:id/folders` and nested client-side via
 *    the `parent_id` self-reference — to any depth, empty folders included.
 *  - Clients that own none of the selected documents stay fully browsable,
 *    but their folders are not offered as destinations: a document can only
 *    move/copy inside its own client file (spec §7/§8 — the backend
 *    independently validates + rejects a cross-client destination).
 *  - The picked destination shows its complete folder path; confirming runs
 *    the operation (Cancel / Confirm, §10).
 */
import { useMemo, useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Button, Modal } from '../../components/ui';
import { filesApi, type ClientFile, type FolderResponse } from '../../lib/api/files';
import { apiErrorDetail } from '../../lib/api/error';

/** Minimal view of a selected document (enough for destination rules + labels). */
export interface DestDocRef {
  docId: string;
  docName: string;
  clientFileId: string;
  clientName: string;
}

/** A destination: a client file + an optional folder inside it (null = root). */
export interface FolderDest {
  clientFileId: string;
  folderId: string | null;
  /** The folder's normalized full path (e.g. "Accounting/2025/Invoices"). */
  folderPath?: string;
}

export default function FolderDestinationBrowser({
  mode,
  docs,
  busy,
  error,
  onConfirm,
  onClose,
}: {
  mode: 'move' | 'copy';
  /** The document(s) being moved/copied. */
  docs: DestDocRef[];
  /** An execute is in flight (Confirm is disabled). */
  busy: boolean;
  /** The last execute's failure (server message), shown near the confirm bar. */
  error?: string | null;
  onConfirm: (dest: FolderDest) => void;
  onClose: () => void;
}) {
  const verb = mode === 'move' ? 'Move' : 'Copy';
  const title =
    docs.length === 1
      ? `${verb} “${docs[0].docName}”`
      : `${verb} ${docs.length} documents`;

  // Expand the clients that OWN the selected documents by default, so the
  // relevant tree is immediately navigable; the rest stay collapsed but are
  // all visible (spec §7 — every accessible client is in the browser).
  const sourceCfs = useMemo(() => new Set(docs.map((d) => d.clientFileId)), [docs]);
  const [openClients, setOpenClients] = useState<Set<string>>(() => new Set(sourceCfs));
  const [dest, setDest] = useState<FolderDest | null>(null);

  const cfsQuery = useQuery({
    queryKey: ['client-files'],
    queryFn: () => filesApi.clientFiles(),
    staleTime: 60_000,
  });
  const cfs: ClientFile[] = cfsQuery.data ?? [];

  // Docs that would NOT land in the picked destination (they live in a
  // different client file) — the confirmation notes them (spec §8).
  const skippedCount = dest ? docs.filter((d) => d.clientFileId !== dest.clientFileId).length : 0;

  const destClient = dest ? cfs.find((c) => c.id === dest.clientFileId) : null;

  return (
    <Modal
      open
      onClose={onClose}
      title={title}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>
            Cancel
          </Button>
          <Button size="sm" disabled={!dest || busy} loading={busy} onClick={() => dest && onConfirm(dest)}>
            Confirm {mode}
          </Button>
        </>
      }
    >
      <div className="fd-fb-wrap">
        {cfsQuery.isLoading ? (
          <p className="fd-fb-empty">Loading your clients…</p>
        ) : cfsQuery.isError ? (
          <p className="fd-fb-empty" role="alert">
            Couldn’t load your clients — {apiErrorDetail(cfsQuery.error)}
          </p>
        ) : cfs.length === 0 ? (
          <p className="fd-fb-empty">No client folders available yet.</p>
        ) : (
          <div className="fd-fb-panel" aria-label="Destination folder tree">
            {cfs.map((cf) => (
              <ClientTree
                key={cf.id}
                cf={cf}
                open={openClients.has(cf.id)}
                onToggle={() =>
                  setOpenClients((prev) => {
                    const next = new Set(prev);
                    if (next.has(cf.id)) next.delete(cf.id);
                    else next.add(cf.id);
                    return next;
                  })
                }
                sourceCount={docs.filter((d) => d.clientFileId === cf.id).length}
                selectable={sourceCfs.has(cf.id)}
                dest={dest}
                onSelect={(d) => setDest(d)}
              />
            ))}
          </div>
        )}

        {error && (
          <p className="fd-fb-error" role="alert">
            {error}
          </p>
        )}

        <p className="fd-fb-note">
          Documents can only move/copy inside their own client file. Other clients stay
          fully browsable, but their folders are not valid destinations — the server
          rejects a cross-client move/copy too (spec §8).
        </p>

        {dest && (
          <div className="fd-fb-confirm" role="status">
            <div className="fd-fb-confirm-text">
              <p className="fd-fb-crumb">
                <strong>{verb} {docs.length === 1 ? 'this document' : `${docs.length} documents`} to</strong>{' '}
                <span className="fd-fb-crumb-path">
                  {destClient ? destClient.name : dest.clientFileId}
                  {dest.folderId ? ` › ${dest.folderPath ?? dest.folderId}` : ' (root)'}
                </span>
              </p>
              {skippedCount > 0 && (
                <p className="fd-fb-note is-warn">
                  {skippedCount} of {docs.length} document{skippedCount === 1 ? '' : 's'} belong to
                  another client and will stay in place.
                </p>
              )}
            </div>
            <Button size="sm" disabled={busy} loading={busy} onClick={() => onConfirm(dest)}>
              {mode === 'move' ? 'Move here' : 'Copy here'}
            </Button>
          </div>
        )}
      </div>
    </Modal>
  );
}

// ── One client: header row + its nested folder tree ────────────────────────

function ClientTree({
  cf,
  open,
  onToggle,
  sourceCount,
  selectable,
  dest,
  onSelect,
}: {
  cf: ClientFile;
  open: boolean;
  onToggle: () => void;
  /** How many of the selected docs live in this client (0 → not a source). */
  sourceCount: number;
  /** True when this client owns at least one selected document. */
  selectable: boolean;
  dest: FolderDest | null;
  onSelect: (dest: FolderDest) => void;
}) {
  const foldersQuery = useQuery({
    queryKey: ['client-files', cf.id, 'folders'],
    queryFn: () => filesApi.folders(cf.id),
    enabled: open,
  });
  // The dedicated tree call is authoritative; the client list may embed a
  // folders snapshot we can use before the tree arrives.
  const flat: FolderResponse[] = foldersQuery.data ?? cf.folders ?? [];
  const roots = useMemo(() => childrenOf(flat, null), [flat]);

  return (
    <div className="fd-fb-client-block">
      <button
        type="button"
        className={`fd-fb-client ${open ? 'is-open' : ''}`}
        onClick={onToggle}
        aria-expanded={open}
      >
        <span className="fd-fb-chev" aria-hidden="true">{open ? '▾' : '▸'}</span>
        <span className="fd-fb-glyph" aria-hidden="true">🗂</span>
        <span className="fd-fb-client-name">{cf.name}</span>
        {sourceCount > 0 ? (
          <span className="fd-fb-client-count">{sourceCount} selected</span>
        ) : (
          <span className="fd-fb-client-count is-off" title="None of the selected documents are in this client">
            browse only
          </span>
        )}
      </button>

      {open && (
        <div className="fd-fb-tree">
          {/* The client root is always a valid destination (an empty client
              file is selectable too — spec §7). */}
          <button
            type="button"
            disabled={!selectable}
            title={selectable ? undefined : 'Documents can only move/copy within their own client file'}
            className={`fd-fb-node fd-fb-node-root ${dest?.clientFileId === cf.id && dest.folderId === null ? 'is-selected' : ''} ${selectable ? '' : 'is-dimmed'}`}
            onClick={() => onSelect({ clientFileId: cf.id, folderId: null })}
          >
            <span className="fd-fb-glyph" aria-hidden="true">📁</span> {cf.name} — root
          </button>

          {foldersQuery.isLoading ? (
            <p className="fd-fb-empty fd-fb-tree-item">Loading folders…</p>
          ) : foldersQuery.isError ? (
            <div className="fd-fb-empty fd-fb-tree-item" role="alert">
              Couldn’t load folders — {apiErrorDetail(foldersQuery.error)}{' '}
              <button type="button" className="fd-fb-retry" onClick={() => void foldersQuery.refetch()}>
                Retry
              </button>
            </div>
          ) : roots.length === 0 ? (
            <p className="fd-fb-empty is-off fd-fb-tree-item">
              No folders in this client yet — pick the root above.
            </p>
          ) : (
            roots.map((f) => (
              <FolderNode
                key={f.id}
                folder={f}
                depth={0}
                flat={flat}
                cf={cf}
                selectable={selectable}
                dest={dest}
                onSelect={onSelect}
              />
            ))
          )}
        </div>
      )}
    </div>
  );
}

/** Recursive folder node: expand/collapse arrow when it has children,
 *  indented by depth (spec §2 — nested subfolders to any depth). */
function FolderNode({
  folder,
  depth,
  flat,
  cf,
  selectable,
  dest,
  onSelect,
}: {
  folder: FolderResponse;
  depth: number;
  flat: FolderResponse[];
  cf: ClientFile;
  selectable: boolean;
  dest: FolderDest | null;
  onSelect: (dest: FolderDest) => void;
}) {
  const [open, setOpen] = useState(true); // folders open by default (Explorer-like)
  const kids = useMemo(() => childrenOf(flat, folder.id), [flat, folder.id]);

  return (
    <>
      <div className={`fd-fb-noderow ${selectable ? '' : 'is-dimmed'}`}>
        <button
          type="button"
          className="fd-fb-nodehas"
          style={{ visibility: kids.length ? 'visible' : 'hidden', marginLeft: depth * 16 }}
          aria-label={open ? `Collapse ${folder.name}` : `Expand ${folder.name}`}
          aria-expanded={open}
          onClick={() => setOpen((v) => !v)}
        >
          {open ? '▾' : '▸'}
        </button>
        <button
          type="button"
          disabled={!selectable}
          title={selectable ? undefined : 'Documents can only move/copy within their own client file'}
          className={`fd-fb-node ${dest?.clientFileId === cf.id && dest.folderId === folder.id ? 'is-selected' : ''}`}
          onClick={() => onSelect({ clientFileId: cf.id, folderId: folder.id, folderPath: folder.path })}
        >
          <span className="fd-fb-glyph" aria-hidden="true">📁</span> {folder.name}
          {kids.length > 0 ? <span className="fd-fb-node-count">{kids.length}</span> : null}
        </button>
      </div>
      {open &&
        kids.map((k) => (
          <FolderNode
            key={k.id}
            folder={k}
            depth={depth + 1}
            flat={flat}
            cf={cf}
            selectable={selectable}
            dest={dest}
            onSelect={onSelect}
          />
        ))}
    </>
  );
}

/** Sibling children of a parent (root when [parentId] is null), Explorer
 *  ordering: sort_order then name. Works to any nesting depth. */
function childrenOf(flat: FolderResponse[], parentId: string | null): FolderResponse[] {
  const mine = flat.filter((f) => (f.parentId ?? null) === parentId);
  return mine.sort((a, b) => a.sortOrder - b.sortOrder || a.name.localeCompare(b.name));
}
