// ── New folder ───────────────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { Button, Modal, Input } from '../../../components/ui';
import { filesApi, type FolderResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';

export function NewFolderModal({
  cfId,
  parentId,
  folders,
  onClose,
  onDone,
}: {
  cfId: string;
  parentId?: string;
  folders: FolderResponse[];
  onClose: () => void;
  onDone: () => void;
}) {
  const [name, setName] = useState('');
  const [parent, setParent] = useState(parentId ?? '');
  const duplicate = folders.some((item) => (item.parentId ?? '') === parent && item.name.toLowerCase() === name.trim().toLowerCase());
  const mut = useMutation({
    mutationFn: () => filesApi.createFolder(cfId, name, parent || undefined),
    onSuccess: () => {
      onClose();
      onDone();
    },
  });
  return (
    <Modal
      open
      onClose={onClose}
      title="New folder"
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>
            Cancel
          </Button>
          <Button size="sm" loading={mut.isPending} onClick={() => mut.mutate()} disabled={!name.trim() || duplicate}>
            Create
          </Button>
        </>
      }
    >
      <div className="space-y-2">
        <Input value={name} onChange={(e) => setName(e.target.value)} placeholder="Folder name" autoFocus />
        {duplicate && <p role="alert" className="text-sm text-red-700">A folder with this name already exists here.</p>}
        <select
          className="w-full rounded-md border border-slate-300 px-2 py-1.5 text-sm"
          value={parent}
          onChange={(e) => setParent(e.target.value)}
        >
          <option value="">(root)</option>
          {folders.map((f) => (
            <option key={f.id} value={f.id}>
              {f.path}
            </option>
          ))}
        </select>
      </div>
      {mut.error ? <p className="mt-2 text-xs text-red-600">{apiErrorDetail(mut.error)}</p> : null}
    </Modal>
  );
}
