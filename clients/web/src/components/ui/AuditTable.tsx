import { Fragment, useState, type ReactNode } from 'react';
import { Badge, type BadgeTone } from './Badge';

export interface AuditRow {
  id: string;
  occurredAt: string; // ISO
  actor: string;
  actorType: string;
  action: string;
  resourceType: string;
  resourceId?: string;
  /** Truncated hash, shown in mono with copy-on-click. */
  hash: string;
  status: 'SEALED' | 'LOGGED' | 'PENDING';
  /** Raw JSON details, revealed in the row-expansion drawer. */
  details?: Record<string, unknown>;
}

function actionTone(action: string): BadgeTone {
  const a = action.toLowerCase();
  if (a.includes('fail') || a.includes('error') || a.includes('deny')) return 'danger';
  if (a.includes('success') || a.includes('created') || a.includes('rotated')) return 'success';
  if (a.includes('write') || a.includes('delete') || a.includes('suspend')) return 'warning';
  return 'default';
}

/**
 * Audit events table — the immutability surface. Hash cells are mono,
 * truncated, copy-on-click. Row click opens the JSON details drawer.
 */
export function AuditTable({ rows, emptyState }: { rows: AuditRow[]; emptyState?: ReactNode }) {
  const [open, setOpen] = useState<string | null>(null);
  if (rows.length === 0 && emptyState) return <>{emptyState}</>;
  if (rows.length === 0) return <p className="p-6 text-sm text-slate-400">No audit events yet.</p>;

  const copyHash = (id: string) => {
    const row = rows.find((r) => r.id === id);
    if (row?.hash) {
      navigator.clipboard?.writeText(row.hash).catch(() => {});
    }
  };

  return (
    <div className="overflow-hidden rounded-lg border border-line">
      <table className="w-full border-collapse text-sm">
        <thead>
          <tr className="bg-surface-subtle text-xs uppercase tracking-wide text-slate-500">
            <th className="px-3 py-2 text-left font-medium">Time</th>
            <th className="px-3 py-2 text-left font-medium">Actor</th>
            <th className="px-3 py-2 text-left font-medium">Action</th>
            <th className="px-3 py-2 text-left font-medium">Resource</th>
            <th className="px-3 py-2 text-left font-medium">Hash</th>
            <th className="px-3 py-2 text-left font-medium">Status</th>
          </tr>
        </thead>
        <tbody>
          {rows.map((r) => (
            <Fragment key={r.id}>
              <tr
                onClick={() => setOpen(open === r.id ? null : r.id)}
                className="cursor-pointer border-t border-line hover:bg-surface-subtle"
              >
                <td className="whitespace-nowrap px-3 py-2 text-slate-500">{r.occurredAt}</td>
                <td className="px-3 py-2 text-ink">{r.actor}</td>
                <td className="px-3 py-2">
                  <Badge tone={actionTone(r.action)} mono>
                    {r.action}
                  </Badge>
                </td>
                <td className="px-3 py-2 text-slate-500">{r.resourceType}</td>
                <td className="px-3 py-2">
                  <button
                    type="button"
                    onClick={(e) => {
                      e.stopPropagation();
                      copyHash(r.id);
                    }}
                    className="font-mono text-xs text-slate-500 hover:text-brand-600"
                    title="Copy hash"
                  >
                    {r.hash} ⧉
                  </button>
                </td>
                <td className="px-3 py-2">
                  <Badge tone={r.status === 'SEALED' ? 'success' : r.status === 'PENDING' ? 'warning' : 'default'}>{r.status}</Badge>
                </td>
              </tr>
              {open === r.id ? (
                <tr key={`${r.id}-detail`} className="bg-surface-subtle/50">
                  <td colSpan={6} className="px-3 py-3">
                    <p className="mb-1 text-xs font-medium uppercase tracking-wide text-slate-400">Details</p>
                    <pre className="max-h-40 overflow-auto rounded bg-slate-900 p-3 font-mono text-xs text-slate-100">
                      {JSON.stringify(r.details ?? {}, null, 2)}
                    </pre>
                  </td>
                </tr>
              ) : null}
            </Fragment>
          ))}
        </tbody>
      </table>
    </div>
  );
}
