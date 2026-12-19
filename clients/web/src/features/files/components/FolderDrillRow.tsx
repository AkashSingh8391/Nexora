// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import type { FolderResponse } from '../../../lib/api/files';
import { Art } from '../../onboarding/Onboarding';

interface FolderDrillRowProps {
  folder: FolderResponse;
  docCount: number;
  onOpen: () => void;
  /** Drive v2: share this specific folder's documents (omitted when the
   *  caller can't create share links). */
  onShare?: () => void;
  // ── Folder drag-and-drop move ────────────────────────────────────────────
  /** This row is a valid DRAG SOURCE (caller may drag folders). */
  draggable: boolean;
  /** This row is the one currently being dragged (visual feedback). */
  isDragging: boolean;
  /** A dragged folder can be dropped here (valid → purple ring). */
  dropValid: boolean;
  /** A dragged folder is over here but it's a PROHIBITED destination
   *  (itself / a descendant → maroon ring). */
  dropInvalid: boolean;
  onDragStart: () => void;
  onDragEnd: () => void;
  /** Hover / leave / drop on this folder as a destination. */
  onDragOverFolder: () => void;
  onDropFolder: () => void;
}

/** Figma 131:68 "Folder list" row: folder icon + name, a document count,
 *  an "Open folder →" link, and (when the caller can share links) a small
 *  Share button. Now also a drag-and-drop move target: the whole row is a
 *  drag source and a drop target (Windows-Explorer style). */
export function FolderDrillRow({
  folder,
  docCount,
  onOpen,
  onShare,
  draggable,
  isDragging,
  dropValid,
  dropInvalid,
  onDragStart,
  onDragEnd,
  onDragOverFolder,
  onDropFolder,
}: FolderDrillRowProps) {
  const rowClass = [
    'fd-sd-folderrow',
    isDragging ? 'is-dragging' : '',
    dropValid ? 'is-drop-target' : '',
    dropInvalid ? 'is-drop-invalid' : '',
  ]
    .filter(Boolean)
    .join(' ');

  return (
    <div
      className={rowClass}
      data-testid={`folder-row-${folder.name}`}
      draggable={draggable}
      onDragStart={(e) => {
        if (!draggable) return;
        e.dataTransfer.effectAllowed = 'move';
        e.dataTransfer.setData('text/nexora-folder', folder.id);
        onDragStart();
      }}
      onDragEnd={onDragEnd}
      onDragOver={(e) => {
        // Only accept a folder drag over this destination.
        if (e.dataTransfer.types.includes('text/nexora-folder')) {
          e.preventDefault(); // required to allow the drop
          e.dataTransfer.dropEffect = dropValid ? 'move' : 'none';
          onDragOverFolder();
        }
      }}
      onDrop={(e) => {
        e.preventDefault();
        if (e.dataTransfer.types.includes('text/nexora-folder')) onDropFolder();
      }}
    >
      <span
        className="fd-sd-folderrow-nameclick"
        role="button"
        tabIndex={0}
        onClick={onOpen}
        onKeyDown={(e) => {
          if (e.key === 'Enter') onOpen();
        }}
      >
        <span className="fd-sd-folderrow-tile" aria-hidden="true">
          <Art name="folder.svg" />
        </span>
        <span className="fd-sd-folderrow-body">
          <span className="fd-sd-folderrow-name">{folder.name}</span>
          <span className="fd-sd-folderrow-path">{folder.path}</span>
        </span>
      </span>
      <span className="fd-sd-folderrow-count">
        {docCount} document{docCount === 1 ? '' : 's'}
      </span>
      {onShare && (
        <span
          role="button"
          tabIndex={0}
          className="fd-sd-folderrow-share"
          title={`Share this folder (its ${docCount} document${docCount === 1 ? '' : 's'})`}
          onClick={(e) => {
            e.stopPropagation();
            onShare();
          }}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              e.stopPropagation();
              onShare();
            }
          }}
        >
          🔗 Share
        </span>
      )}
      <span className="fd-sd-folderrow-open" role="button" tabIndex={0} onClick={onOpen} onKeyDown={(e) => { if (e.key === 'Enter') onOpen(); }}>
        Open folder <span aria-hidden="true">→</span>
      </span>
    </div>
  );
}
