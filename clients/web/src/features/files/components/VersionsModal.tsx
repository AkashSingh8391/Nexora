// ── Versions ────────────────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Button, Badge, Modal } from '../../../components/ui';
import { filesApi } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';
import { fmtDate, fmtSize } from './shared';

export function VersionsModal({ cfId, documentId, onClose }: { cfId: string; documentId: string; onClose: () => void }) {
  const qc = useQueryClient();
  const versions = useQuery({
    queryKey: ['client-files', cfId, 'documents', documentId, 'versions'],
    queryFn: () => filesApi.versions(cfId, documentId),
  });
  const restoreMut = useMutation({
    mutationFn: (v: number) => filesApi.restoreVersion(cfId, documentId, v),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['client-files'] }),
  });

  return (
    <Modal open onClose={onClose} title="Version history" footer={<Button onClick={onClose}>Close</Button>}>
      {versions.data?.length === 0 ? (
        <p className="text-sm text-slate-500">No versions recorded.</p>
      ) : (
        <table className="w-full text-sm">
          <tbody>
            {(versions.data ?? []).map((v) => (
              <tr key={v.version} className="border-t border-slate-100">
                <td className="py-1.5 pr-3">
                  <Badge tone={v.version === 1 ? 'default' : 'info'}>v{v.version}</Badge>
                </td>
                <td className="pr-3 text-xs text-slate-500">
                  {fmtSize(v.sizeBytes)} · {fmtDate(v.uploadedAt)}
                </td>
                <td className="pr-3 text-xs text-slate-400">{v.changeNote ?? '—'}</td>
                <td className="text-right">
                  <button
                    className="text-indigo-600 hover:underline text-xs"
                    onClick={() => restoreMut.mutate(v.version)}
                    disabled={restoreMut.isPending}
                  >
                    Restore
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {restoreMut.error ? <p className="mt-2 text-xs text-red-600">{apiErrorDetail(restoreMut.error)}</p> : null}
    </Modal>
  );
}
