/**
 * Per-row three-dot ("⋯") actions menu.
 * Extracted verbatim from FilesPage.tsx (code-organization refactor only).
 */
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { DocRow } from './shared';
import { docDisplayName } from './shared';

interface DocRowMenuProps {
  row: DocRow;
  canWrite: boolean;
  /** Drive v2: open the share modal preset to this document. Absent when
   *  the caller can't create share links (share_link:create). */
  onShare?: () => void;
  onDownload: () => void;
  onMove: () => void;
  onHistory: () => void;
  onRename: () => void;
  onRetention: () => void;
  onDuplicate: () => void;
  onDelete: () => void;
}

/**
 * The document row's three-dot menu (Figma 456:808 "Hover any media card to
 * access Share, Star and More"): a small "⋯" trigger at the row's right
 * edge that opens a dropdown listing every row action — Share link,
 * Download, Move, History, Rename, Retention, Duplicate, Delete. Closes on
 * outside click, Escape, or after choosing an item.
 */
export function DocRowMenu({
  row,
  canWrite,
  onShare,
  onDownload,
  onMove,
  onHistory,
  onRename,
  onRetention,
  onDuplicate,
  onDelete,
}: DocRowMenuProps) {
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const menuRef = useRef<HTMLDivElement>(null);
  /** The fixed viewport position the open menu renders at (see below). */
  const [menuPos, setMenuPos] = useState<{ top: number; left: number } | null>(null);

  useLayoutEffect(() => {
    if (!open || !menuPos) return;

    const triggerRect = triggerRef.current?.getBoundingClientRect();
    const menuRect = menuRef.current?.getBoundingClientRect();
    if (!triggerRect || !menuRect) return;

    const gap = 6;
    const padding = 8;
    const fitsBelow = triggerRect.bottom + gap + menuRect.height <= window.innerHeight - padding;
    const preferredTop = fitsBelow
      ? triggerRect.bottom + gap
      : triggerRect.top - menuRect.height - gap;
    const maxTop = window.innerHeight - menuRect.height - padding;
    const top = Math.max(padding, Math.min(preferredTop, maxTop));

    if (top !== menuPos.top) {
      setMenuPos((current) => (current ? { ...current, top } : current));
    }
  }, [open, menuPos]);

  const toggle = () => {
    if (open) {
      setOpen(false);
      setMenuPos(null);
      return;
    }
    // The documents card is `overflow: hidden` (Figma rounded corners), so a
    // menu positioned inside the row would be clipped — render it fixed at
    // the trigger's viewport position instead.
    const rect = triggerRef.current?.getBoundingClientRect();
    if (rect) {
      const MENU_W = 190;
      const left = Math.max(8, Math.min(rect.right - MENU_W, window.innerWidth - MENU_W - 8));
      setMenuPos({ top: rect.bottom + 6, left });
    }
    setOpen(true);
  };

  // Close on outside click, Escape, or scroll (the fixed menu would drift).
  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) {
        setOpen(false);
        setMenuPos(null);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setOpen(false);
        setMenuPos(null);
      }
    };
    const onScroll = () => {
      setOpen(false);
      setMenuPos(null);
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    window.addEventListener('scroll', onScroll, true);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
      window.removeEventListener('scroll', onScroll, true);
    };
  }, [open]);

  const pick = (action: () => void) => {
    setOpen(false);
    setMenuPos(null);
    action();
  };

  const items: {
    label: string;
    glyph: string;
    action: () => void;
    danger?: boolean;
    writeOnly?: boolean;
    /** Gated on `share_link:create` rather than `client_file:write`. */
    shareOnly?: boolean;
  }[] = [
    ...(onShare ? [{ label: 'Share link', glyph: '↗', action: onShare, shareOnly: true }] : []),
    { label: 'Download', glyph: '↓', action: onDownload },
    // Drive v2: share this specific document (opens the share modal preset
    // to it). Appears only when the caller can create share links.
    ...(onShare ? [{ label: 'Share', glyph: '🔗', action: onShare } as const] : []),
    { label: 'Move', glyph: '⇄', action: onMove, writeOnly: true },
    { label: 'History', glyph: '⟲', action: onHistory, writeOnly: true },
    { label: 'Rename', glyph: '✎', action: onRename, writeOnly: true },
    { label: 'Retention', glyph: '⚑', action: onRetention, writeOnly: true },
    { label: 'Duplicate', glyph: '⧉', action: onDuplicate, writeOnly: true },
    { label: 'Delete', glyph: '✕', action: onDelete, danger: true, writeOnly: true },
  ];

  return (
    <div className="fd-sd-kebab" ref={rootRef}>
      <button
        ref={triggerRef}
        type="button"
        className="fd-sd-kebab-trigger"
        aria-label={`Actions for ${docDisplayName(row.doc.originalName)}`}
        aria-haspopup="menu"
        aria-expanded={open}
        onClick={toggle}
      >
        ⋯
      </button>
      {open && menuPos && (
        <div
          ref={menuRef}
          className="fd-sd-kebab-menu"
          style={{ top: menuPos.top, left: menuPos.left }}
          role="menu"
          aria-label={`Actions for ${docDisplayName(row.doc.originalName)}`}
        >
          {items
            .filter((i) => (!i.writeOnly || canWrite) && (!i.shareOnly || onShare !== undefined))
            .map((i) => (
              <button
                key={i.label}
                type="button"
                role="menuitem"
                className={`fd-sd-kebab-item ${i.danger ? 'is-danger' : ''}`}
                onClick={() => pick(i.action)}
              >
                <span className="fd-sd-kebab-glyph" aria-hidden="true">
                  {i.glyph}
                </span>
                {i.label}
              </button>
            ))}
        </div>
      )}
    </div>
  );
}
