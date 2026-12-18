// ── Rename folder ───────────────────────────────────────────────────────────
// Extracted verbatim from FilesPage.tsx (code-organization refactor only).
import { useState } from 'react';
import { useMutation } from '@tanstack/react-query';
import { Button, Modal, Input } from '../../../components/ui';
import { filesApi, type FolderResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';

export function RenameFolderModal({
  cfId,
  folder,
  onClose,
  onDone,
}: {
  cfId: string;
  folder: FolderResponse;
  onClose: () => void;
  onDone: () => void;
}) {
  const [name, setName] = useState(folder.name);
  const mut = useMutation({
    mutationFn: () => filesApi.renameFolder(cfId, folder.id, { name }),
    onSuccess: () => {
      onClose();
      onDone();
    },
  });
  return (
    <Modal
      open
      onClose={onClose}
      title="Rename folder"
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>
            Cancel
          </Button>
          <Button size="sm" loading={mut.isPending} onClick={() => mut.mutate()} disabled={!name.trim()}>
            Rename
          </Button>
        </>
      }
    >
      <Input value={name} onChange={(e) => setName(e.target.value)} autoFocus />
      {mut.error ? <p className="mt-2 text-xs text-red-600">{apiErrorDetail(mut.error)}</p> : null}
    </Modal>
  );
}
