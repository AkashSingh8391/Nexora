// ── Move folder (change parent / reorder) ───────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useMemo, useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { Button, Modal } from '../../../components/ui';
import { filesApi, type FolderResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';

export function MoveFolderModal({
  cfId,
  folder,
  folders,
  onClose,
  onDone,
}: {
  cfId: string;
  folder: FolderResponse;
  folders: FolderResponse[];
  onClose: () => void;
  onDone: () => void;
}) {
  const [target, setTarget] = useState(folder.parentId ?? '');
  // Exclude the folder itself and its descendants — moving into your own
  // sub-tree is rejected by the backend ("Cannot move a folder into its own
  // sub-tree"), so don't offer it in the picker.
  const descendantIds = useMemo(() => {
    const set = new Set<string>();
    let frontier = [folder.id];
    while (frontier.length > 0) {
      const next = folders.filter((f) => frontier.includes(f.parentId ?? '')).map((f) => f.id);
      next.forEach((id) => set.add(id));
      frontier = next;
    }
    return set;
  }, [folder, folders]);
  const mut = useMutation({
    // `moveFolder` sends the explicit parentChanged flag so a move BACK TO
    // THE ROOT (target == '') is expressible; the legacy renameFolder shape
    // cannot distinguish "no parent" from "no change".
    mutationFn: () => filesApi.moveFolder(cfId, folder.id, target || null),
    onSuccess: () => {
      onClose();
      onDone();
    },
  });
  return (
    <Modal
      open
      onClose={onClose}
      title={`Move "${folder.name}"`}
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>
            Cancel
          </Button>
          <Button size="sm" loading={mut.isPending} onClick={() => mut.mutate()}>
            Move
          </Button>
        </>
      }
    >
      <select
        className="w-full rounded-md border border-slate-300 px-2 py-1.5 text-sm"
        value={target}
        onChange={(e) => setTarget(e.target.value)}
      >
        <option value="">(root)</option>
        {folders
          .filter((f) => f.id !== folder.id && !descendantIds.has(f.id))
          .map((f) => (
            <option key={f.id} value={f.id}>
              {f.path}
            </option>
          ))}
      </select>
      <p className="mt-2 text-xs text-slate-400">
        Descendants keep their relative positions; the backend rebuilds their paths.
      </p>
      {mut.error ? <p className="mt-2 text-xs text-red-600">{apiErrorDetail(mut.error)}</p> : null}
    </Modal>
  );
}
