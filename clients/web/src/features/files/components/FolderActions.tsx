import { useState } from 'react';
import { Button, Input, Modal } from '../../../components/ui';
import { filesApi, type FolderResponse } from '../../../lib/api/files';
import { apiErrorDetail } from '../../../lib/api/error';

export function FolderActions({ folder, folders, cfId, create, rename, move, refresh }: {
  folder: FolderResponse;
  folders: FolderResponse[];
  cfId: string;
  create: () => void;
  rename: () => void;
  move: () => void;
  refresh: () => void;
}) {
  const [action, setAction] = useState('');
  const [parent, setParent] = useState('');
  const [name, setName] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const deleting = action === 'Delete';
  const duplicate = folders.some(item => (item.parentId ?? '') === parent &&
    item.name.toLowerCase() === name.trim().toLowerCase());
  function choose(value: string) {
    if (value === 'Rename') return rename();
    if (value === 'Move') return move();
    if (value === 'New subfolder') return create();
    setParent(folder.parentId ?? '');
    setName((folder.name.slice(0, 248) + ' - Copy'));
    setAction(value);
    setError('');
  }

  async function submit() {
    setBusy(true);
    setError('');
    let created = false;
    try {
      if (deleting) await filesApi.deleteFolder(cfId, folder.id);
      else {
        const docs = await filesApi.documents(cfId);
        // Use the original tree snapshot so copies can never copy themselves.
        async function copy(src: FolderResponse, label: string, to?: string) {
          const dest = await filesApi.createFolder(cfId, label, to);
          created = true;
          const ids = docs.filter(doc => doc.folderId === src.id).map(doc => doc.id);
          for (let i = 0; i < ids.length; i += 50) {
            const batch = ids.slice(i, i + 50);
            const result = await filesApi.bulkCopy(cfId, batch, dest.id);
            if (result.affected !== batch.length) throw new Error('Some source files could not be copied.');
          }
          for (const child of folders.filter(item => item.parentId === src.id)) {
            await copy(child, child.name, dest.id);
          }
        }
        await copy(folder, name.trim(), parent || undefined);
      }
      setAction('');
    } catch (e) {
      setError((created ? 'Partial copy. Check the destination before continuing. ' : '') + apiErrorDetail(e));
    } finally {
      refresh();
      setBusy(false);
    }
  }
  return <>
    <select className="rounded-lg border border-violet-100 bg-white px-2 py-2 text-sm text-violet-800"
      aria-label={'Actions for ' + folder.name} value="" onChange={e => choose(e.target.value)}>
      <option disabled value="">Actions</option>
      <option>New subfolder</option><option>Rename</option><option>Move</option>
      <option>Copy</option><option>Duplicate</option>
      {(!folder.folderKind || folder.folderKind === 'CUSTOM') && <option>Delete</option>}
    </select>
    {action && <Modal open title={action + ' folder'} onClose={() => !busy && setAction('')}
      footer={<>
        <Button variant="ghost" disabled={busy} onClick={() => setAction('')}>Cancel</Button>
        <Button loading={busy} disabled={!deleting && (!name.trim() || duplicate)}
          className={deleting ? 'bg-red-700 text-white' : ''} onClick={() => void submit()}>{action}</Button>
      </>}>
      {deleting ? <p>Delete {folder.name}? Only empty folders can be deleted.</p> : <>
        <Input label="Folder name" maxLength={255} value={name} onChange={e => setName(e.target.value)} />
        {action === 'Copy' && <select aria-label="Destination" className="mt-3 w-full rounded border p-2"
          value={parent} onChange={e => setParent(e.target.value)}>
          <option value="">Client file root</option>
          {folders.filter(item => item.id !== folder.id && !item.path.startsWith(folder.path + '/'))
            .map(item => <option key={item.id} value={item.id}>{item.path}</option>)}
        </select>}
        {duplicate && <p role="alert">A folder with that name already exists here.</p>}
      </>}
      {error && <p role="alert" className="mt-3 text-sm text-red-700">{error}</p>}
    </Modal>}
  </>;
}
