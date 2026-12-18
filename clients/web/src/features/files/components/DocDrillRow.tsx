// ── Drill-down rows (Figma 131:68 folder list / 132:112 document list) ─
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).

import type { DocumentResponse } from '../../../lib/api/files';
import { CaptureStatusBadge } from '../../../components/ui';
import { DocRowMenu } from './DocRowMenu';
import { type DocRow, fmtDate, docDisplayName } from './shared';

/** File extension label for the small format tile (Figma 132:104 "PDF"). */
function extOf(name: string): string {
  const m = /\.([a-z0-9]+)$/i.exec(name);
  return m ? m[1].toUpperCase() : 'FILE';
}

interface DocDrillRowProps {
  cfId: string;
  doc: DocumentResponse;
  clientName: string;
  canWrite: boolean;
  /** Sprint 4: session-observed capture status for this document (if any).
   *  The listing API doesn't carry it — it's sourced from the upload
   *  responses in the current session, so this may be undefined. */
  captureStatus?: string;
  /** Drive v2: share this document (omitted when share_link:create is absent). */
  onShare?: () => void;
  onPreview: () => void;
  onDownload: () => void;
  onMove: () => void;
  onHistory: () => void;
  onRename: () => void;
  onRetention: () => void;
  onDuplicate: () => void;
  onDelete: () => void;
}

/** Figma 132:112 "Document list" row: a small format tile + name, version,
 *  last updated, a "Preview →" link, and the ⋯ actions menu. */
export function DocDrillRow({
  cfId,
  doc,
  clientName,
  canWrite,
  captureStatus,
  onShare,
  onPreview,
  onDownload,
  onMove,
  onHistory,
  onRename,
  onRetention,
  onDuplicate,
  onDelete,
}: DocDrillRowProps) {
  const row: DocRow = { doc, clientFileId: cfId, clientName };
  return (
    <div className="fd-sd-drillrow">
      <span className="fd-sd-drillrow-tile" aria-hidden="true">
        {extOf(doc.originalName)}
      </span>
      <div className="fd-sd-drillrow-body">
        {/* Sprint 4: the capture-status badge (session-observed) sits next to
            the name; the name keeps its ellipsis via min-w-0. */}
        <div className="flex min-w-0 items-center gap-2">
          <button
            className="fd-sd-drillrow-name min-w-0"
            onClick={onPreview}
            title="Open preview"
          >
            {docDisplayName(doc.originalName)}
          </button>
          <CaptureStatusBadge status={captureStatus} className="flex-none" />
        </div>
        <p className="fd-sd-drillrow-meta">
          v{doc.version}
          {doc.retentionUntil ? ' · retention' : ''}
          {' · '}{fmtDate(doc.uploadedAt)}
        </p>
      </div>
      <button className="fd-sd-drillrow-preview" onClick={onPreview}>
        Preview <span aria-hidden="true">→</span>
      </button>
      <div className="fd-sd-drillrow-actions">
        <DocRowMenu
          row={row}
          canWrite={canWrite}
          onShare={onShare}
          onDownload={onDownload}
          onMove={onMove}
          onHistory={onHistory}
          onRename={onRename}
          onRetention={onRetention}
          onDuplicate={onDuplicate}
          onDelete={onDelete}
        />
      </div>
    </div>
  );
}
