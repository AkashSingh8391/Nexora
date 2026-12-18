/**
 * Small display helpers + shared types used across the Smart Drive
 * components. Extracted verbatim from FilesPage.tsx (code-organization
 * refactor only — no behavior change).
 */
import type { DocumentResponse } from '../../../lib/api/files';

/** Figma "Firm Workspace — Smart Drive" (52:119): full-width layout —
 *  page head + Recycle bin / Upload files actions, a
 *  document search row ("All sources" filter + Browse clients), the
 *  "Client folders" card row, and the "Documents" card with the
 *  Document / Client / Source / Last updated table. */
export interface DocRow {
  folderPath?: string | null;
  doc: DocumentResponse;
  clientFileId: string;
  clientName: string;
}

// ── formatting ──────────────────────────────────────────────────────────────
export function fmtSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
}
export function fmtDate(iso: string | null): string {
  if (!iso) return '—';
  return new Date(iso).toLocaleDateString(undefined, { day: '2-digit', month: 'short', year: 'numeric' });
}

/** Display name for a document. `files.original_name` deliberately carries
 *  connector provenance (a Google Drive import is stored as
 *  `drive//root/<root> [<driveId>]/…/Name.pdf` — the path feeds the
 *  capture pipeline as a classification hint, so it stays in the data),
 *  but the UI should show only the file's actual name. Direct uploads and
 *  renamed documents carry no path separator, so this is a no-op for
 *  them; only the final path segment is stripped. */
export function docDisplayName(originalName: string | null | undefined): string {
  if (!originalName) return '';
  const base = originalName.split(/[/\\]/).pop();
  return base ? base : originalName;
}
