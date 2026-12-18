import { useState } from 'react';
import JSZip from 'jszip';

const limit = 512 * 1024 * 1024;
type Entry = { path: string; file: File };

async function walk(entry: FileSystemEntry): Promise<Entry[]> {
  if (entry.isFile) {
    const file = await new Promise<File>((resolve, reject) =>
      (entry as FileSystemFileEntry).file(resolve, reject));
    return [{ path: entry.fullPath.slice(1), file }];
  }
  const reader = (entry as FileSystemDirectoryEntry).createReader();
  const files: Entry[] = [];
  for (;;) {
    const batch = await new Promise<FileSystemEntry[]>((resolve, reject) => reader.readEntries(resolve, reject));
    if (!batch.length) return files;
    for (const child of batch) files.push(...await walk(child));
  }
}

function validate(path: string) {
  if (!path || path.split(/[\\/]/).some(part => !part || part === '..' || part === '.'))
    throw Error('Invalid archive path: ' + path);
}

export async function prepareArchive(input: File | Entry[]) {
  const paths: string[] = [];
  let archive: File;
  if (Array.isArray(input)) {
    if (!input.length) throw Error('This folder contains no files.');
    if (input.reduce((n, f) => n + f.file.size, 0) > limit) throw Error('Split this folder into smaller batches under 512 MB.');
    const zip = new JSZip();
    for (const {path, file} of input) {
      validate(path);
      if (zip.files[path]) throw Error('Duplicate path: ' + path);
      zip.file(path, file);
      paths.push(path);
    }
    archive = new File([await zip.generateAsync({type:'blob'})], paths[0].split('/')[0] + '.zip', {type:'application/zip'});
  } else {
    archive = input;
    if (archive.size > limit) throw Error('Choose a ZIP under 512 MB.');
    const zip = await JSZip.loadAsync(input);
    zip.forEach((path, item) => {
      if (item.dir) return;
      validate(item.unsafeOriginalName ?? path);
      paths.push(path);
    });
  }
  if (!paths.length) throw Error('The archive contains no files.');
  if (archive.size > limit) throw Error('The packaged archive exceeds 512 MB.');
  return {archive, paths: paths.sort()};
}

export default function ArchivePicker({onChange}: {onChange: (file: File | null) => void}) {
  const [paths,setPaths] = useState<string[]>([]);
  const [busy,setBusy] = useState(false);
  const [error,setError] = useState('');
  async function select(source: File | Entry[] | Promise<Entry[]>) {
    setBusy(true);
    setError('');
    setPaths([]);
    onChange(null);
    try {
      const result = await prepareArchive(await source);
      setPaths(result.paths);
      onChange(result.archive);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Cannot read this archive. Choose another folder or ZIP.');
    } finally { setBusy(false); }
  }
  const style = 'block w-full text-sm file:mr-3 file:rounded-md file:border-0 file:bg-violet-100 file:px-3 file:py-2 file:text-violet-900';
  return <div className="space-y-3 text-sm">
    <fieldset disabled={busy} className="space-y-3 rounded-xl border border-dashed border-violet-300 bg-violet-50 p-4"
      onDragOver={e=>e.preventDefault()} onDrop={e=>{
        e.preventDefault();
        if (busy) return;
        const item = e.dataTransfer.items[0]?.webkitGetAsEntry?.();
        const file = e.dataTransfer.files[0];
        if (e.dataTransfer.items.length !== 1 || (!item && !file)) {
          onChange(null);
          setPaths([]);
          setError('Drop one folder or ZIP at a time.');
        } else void select(item?.isDirectory ? walk(item) : file);
      }}>
      <p className="font-semibold">Drop a ZIP or folder here</p>
      <p>Choose a local folder or a mounted server or NAS folder. Up to 512 MB per archive.</p>
      <label className="block">ZIP archive<input type="file" accept=".zip" className={style}
        onChange={e=>{const f=e.target.files?.[0]; if(f) void select(f); e.target.value='';}} /></label>
      <label className="block">Folder<input type="file" multiple ref={el=>{el?.setAttribute('webkitdirectory','');}} className={style}
        onChange={e=>{const files=Array.from(e.target.files??[]); if(files.length) void select(files.map(file=>({file,path:file.webkitRelativePath || file.name}))); e.target.value='';}} /></label>
    </fieldset>
    {busy && <p role="status">Preparing archive and reading folder structure…</p>}
    {error && <p role="alert" className="text-red-700">{error}</p>}
    {!!paths.length && <details open><summary className="cursor-pointer font-semibold">Review archive · {paths.length} files</summary>
      <ul className="mt-2 max-h-48 overflow-auto rounded-lg bg-surface-subtle p-3">
        {paths.map(path=><li className="break-all py-1" key={path}>{path.split('/').join(' › ')}</li>)}
      </ul>
    </details>}
  </div>;
}
