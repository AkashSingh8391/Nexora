import { useState } from 'react';
import { createPortal } from 'react-dom';
import { filesApi } from '../../lib/api/files';
import { apiStatusOf, apiErrorDetail } from '../../lib/api/error';

export function uploadProblem(error: unknown) {
  const status = apiStatusOf(error);
  const detail = apiErrorDetail(error);
  if (/declared content type|mime type/i.test(detail)) return 'The file format does not match its extension. Save it in the correct format and try again.';
  if (status === 413 || /too large|maximum allowed size/i.test(detail)) return 'The file exceeds the upload size limit.';
  // Content duplicate (the backend SHA-256 gate: identical bytes already in
  // the firm, even under a different filename) — a permanent rejection;
  // renaming or refreshing cannot resolve it.
  if (/duplicate file detected|identical content/i.test(detail))
    return 'Duplicate file detected – this file already exists.';
  if (status === 415 || /blocked|not allowed|unsupported|malware|file type/i.test(detail)) return 'This file type or content is not allowed for security reasons.';
  if (status === 403) return 'You do not have permission to upload to this location.';
  if (status === 401) return 'Sign in again to upload this file.';
  if (status === 409) return 'This file already exists. Refresh the folder before uploading again.';
  // A 0 KB file is a PERMANENT rejection (client pre-check or the server's
  // "Uploaded file is empty" 400): name the cause, never offer Retry.
  if (/file is empty|uploaded file is empty|0 ?kb/i.test(detail))
    return "This file is empty (0 KB) and can't be uploaded.";
  if (status === 400 || status === 422) return 'Check the file name, type and destination before uploading.';
  if (status >= 500 || [408,429].includes(status) || /network|timeout|offline|status code 5\d\d/i.test(detail))
    return 'Upload interrupted. Check your connection or try again later.';
  return 'This file could not be uploaded. Check the file and destination.';
}

/**
 * True only for errors a Retry can actually fix (transient network / server
 * trouble). Permanent rejections — empty files, unsupported types, size
 * overruns, duplicates, auth — must NOT offer Retry. `uploadProblem` marks
 * the transient class with the "Upload interrupted." prefix, so the gate
 * stays one source of truth.
 */
export function isRetryableUploadError(message: string | null | undefined) {
  return !!message && message.startsWith('Upload interrupted.');
}

export function validateUpload(file: File) {
  if (!file.size) throw new Error("This file is empty (0 KB) and cannot be uploaded.");
  if (file.size > 250 * 1024 * 1024) throw new Error('This file exceeds the 250 MB upload limit.');
  if (/\.(html?|xhtml|exe|js|vbs|bat|cmd)$/i.test(file.name) || file.type === 'text/html')
    throw new Error('This file type or content is not allowed for security reasons.');
}

export function nextName(name: string, names: Set<string>) {
  const dot = name.lastIndexOf('.');
  const base = dot > 0 ? name.slice(0, dot) : name;
  const ext = dot > 0 ? name.slice(dot) : '';
  let i = 1;
  while (names.has(base + ' (' + i + ')' + ext)) i++;
  return base + ' (' + i + ')' + ext;
}

type Choice = 'keep' | 'replace' | 'cancel';
type Decision = { choice: Choice; all: boolean };
export function useUploadBatch() {
  const [prompt, setPrompt] = useState<{name:string; multiple:boolean; resolve:(d: Decision)=>void} | null>(null);
  const [all, setAll] = useState(false);
  function answer(choice: Choice) {
    prompt?.resolve({choice, all});
    setPrompt(null);
    setAll(false);
  }
  async function prepare(files: File[], cfId: string | null, folder: string | null) {
    files.forEach(validateUpload);
    const listed = await (cfId ? filesApi.documents(cfId) : filesApi.inboxDocuments())
      .catch(e => { throw new Error(uploadProblem(e)); });
    const entries = listed.filter(d => !d.deletedAt && (d.folderId ?? null) === folder);
    const known = new Map(entries.map(d => [d.originalName, d.sha256]));
    // Content duplicates under a DIFFERENT filename: only documents in this
    // scope that share the file's size AND already carry a known hash can
    // match, so those are the only ones that trigger the (cheap) SHA-256
    // pre-check. The backend content gate (firm-wide SHA-256 → 409) is the
    // authoritative one; this just stops the obvious re-upload up front.
    const shasBySize = new Map<number, Set<string>>();
    for (const d of entries) {
      const s = d.sha256;
      if (s) {
        const set = shasBySize.get(d.sizeBytes) ?? new Set<string>();
        set.add(s.toLowerCase());
        shasBySize.set(d.sizeBytes, set);
      }
    }
    const ready: File[] = [];
    let remembered: Choice | undefined;
    for (const file of files) {
      let name = file.name;
      let hash: string | null = null;
      const sizeShas = shasBySize.get(file.size);
      if (known.has(name) || files.filter(other => other.name === name).length > 1
        || sizeShas || files.some(other => other !== file && other.size === file.size)) {
        const bytes = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
        hash = Array.from(new Uint8Array(bytes), n => n.toString(16).padStart(2,'0')).join('');
      }
      // A different filename whose content is already in this folder (or
      // earlier in this same batch) → refuse up front with the duplicate
      // message; no new document or version is created. The membership test
      // MUST run against the set as it was BEFORE this file's own hash was
      // registered (below) — otherwise has() is always true and any new file
      // that merely shares a byte-size with an existing doc would be
      // wrongly rejected (false positive).
      if (!known.has(name) && sizeShas && hash && sizeShas.has(hash)) {
        throw new Error('Duplicate file detected – this file already exists.');
      }
      if (hash) {
        const set = sizeShas ?? new Set<string>();
        set.add(hash);
        if (!sizeShas) shasBySize.set(file.size, set);
      }
      if (known.has(name)) {
        if (hash && known.get(name)?.toLowerCase() === hash) throw new Error('Duplicate file detected – ' + name + ' is already in this folder with identical content.');
        let choice = remembered;
        if (!choice) {
          const decision = await new Promise<Decision>(resolve => setPrompt({name, multiple: files.length > 1, resolve}));
          choice = decision.choice;
          if (decision.all) remembered = choice;
        }
        if (choice === 'cancel') throw new Error('Upload cancelled. No files were changed.');
        if (choice === 'keep') name = nextName(name, new Set(known.keys()));
      }
      known.set(name, hash);
      ready.push(name === file.name ? file : new File([file], name, {type:file.type,lastModified:file.lastModified}));
    }
    return ready;
  }
  const dialog = prompt && createPortal(
    <div className="fd-overlay" style={{zIndex:1000}} onClick={e => { if (e.target === e.currentTarget) answer('cancel'); }}>
      <div className="w-[460px] max-w-full rounded-xl bg-white p-6 shadow-lg" role="dialog" aria-modal="true"
        aria-label="This file already exists" onKeyDown={e => { if(e.key === 'Escape') answer('cancel'); }}>
        <h3 className="text-lg font-bold">This file already exists</h3>
        <p className="my-3 break-words text-sm">{prompt.name}</p>
        <p className="mb-4 text-sm">Keep both saves a numbered copy. Replace creates a new version.</p>
        {prompt.multiple && <label><input type="checkbox" checked={all} onChange={e => setAll(e.target.checked)} /> Apply to all conflicts</label>}
        <div className="mt-5 flex flex-wrap gap-3">
          <button autoFocus className="fd-btn fd-btn-primary" onClick={() => answer('keep')}>Keep both</button>
          <button className="fd-btn" onClick={() => answer('replace')}>Replace</button>
          <button className="fd-btn" onClick={() => answer('cancel')}>Cancel</button>
        </div>
      </div>
    </div>,document.body);
  return {prepare, dialog};
}
