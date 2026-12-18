import { describe, it, expect, vi, beforeAll } from 'vitest';
import { act, renderHook } from '@testing-library/react';
import { createHash, webcrypto } from 'node:crypto';
import { isRetryableUploadError, nextName, uploadProblem, useUploadBatch, validateUpload } from './useUploadBatch';

// The hook's prepare() pre-check hashes files with WebCrypto; jsdom does
// not implement crypto.subtle, so fall back to node's webcrypto.
beforeAll(() => {
  if (!globalThis.crypto?.subtle) {
    Object.defineProperty(globalThis, 'crypto', { value: webcrypto, configurable: true });
  }
});

vi.mock('../../lib/api/files', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../lib/api/files')>();
  return { ...actual, filesApi: { documents: vi.fn(), inboxDocuments: vi.fn() } };
});
import { filesApi } from '../../lib/api/files';
import type { DocumentResponse } from '../../lib/api/files';

describe('Smart Drive upload decisions', () => {
  it('keeps extensions and skips occupied names', () => {
    expect(nextName('Test.csv', new Set(['Test.csv', 'Test (1).csv']))).toBe('Test (2).csv');
    expect(nextName('report.final.pdf', new Set())).toBe('report.final (1).pdf');
  });
  it('rejects empty and HTML files before sending', () => {
    expect(() => validateUpload(new File([], 'empty.txt'))).toThrow(/0 KB/);
    expect(() => validateUpload(new File(['hello'], 'alert.HTML'))).toThrow(/security/);
  });
  it('distinguishes temporary failures from invalid requests', () => {
    const failure = (status: number) => ({isAxiosError:true, response:{status}});
    expect(uploadProblem(failure(502))).toMatch(/interrupted/);
    expect(uploadProblem(failure(413))).toMatch(/size limit/);
    expect(uploadProblem(failure(400))).not.toMatch(/400|interrupted/);
  });
  it('reports an empty file in plain words and never offers a retry', () => {
    // The server's 400 body ("Uploaded file is empty") and the client-side
    // pre-check both surface as the same friendly line (QA expected result).
    const server400 = {isAxiosError:true, response:{status:400, data:{message:'Uploaded file is empty'}}};
    const clientMsg = validateUploadError(new File([], 'emptyfile.txt'));
    expect(uploadProblem(server400)).toMatch(/empty \(0 KB\)/);
    expect(clientMsg).toMatch(/empty \(0 KB\)/);
    // A permanent 0 KB rejection is not fixable by retrying; a transient
    // failure is. This drives the modal's Retry-button gate.
    expect(isRetryableUploadError(uploadProblem(server400))).toBe(false);
    expect(isRetryableUploadError(clientMsg)).toBe(false);
    expect(isRetryableUploadError(uploadProblem({isAxiosError:true, response:{status:502}}))).toBe(true);
  });
});

/** Mirror of the pre-check: returns the error message for an empty file
 *  (or null when the file is valid), without throwing, so tests can assert
 *  the user-facing line. */
function validateUploadError(file: File): string | null {
  try { validateUpload(file); return null; }
  catch (e) { return e instanceof Error ? e.message : String(e); }
}

// ── Content-hash duplicate pre-check in prepare() (QA: different filename,
//    identical content) ───────────────────────────────────────────────────
function sha256hex(s: string): string {
  return createHash('sha256').update(s).digest('hex');
}
function doc(partial: Partial<DocumentResponse> & { originalName: string; sizeBytes: number }): DocumentResponse {
  const base: DocumentResponse = {
    id: 'doc-1', clientFileId: 'cf', folderId: null, filename: 'f',
    originalName: '', mimeType: 'application/pdf', sha256: null, sizeBytes: 0,
    version: 1, isLatest: true, uploadedBy: null, uploadedAt: '', deletedAt: null, retentionUntil: null,
    retentionTimezone: null,
  };
  return { ...base, ...partial };
}

describe('prepare() content-duplicate pre-check', () => {
  async function run(files: File[], listed: DocumentResponse[]) {
    vi.mocked(filesApi.documents).mockResolvedValue(listed as never);
    const { result } = renderHook(() => useUploadBatch());
    let error: unknown = null;
    let ready: File[] | undefined;
    await act(async () => {
      try { ready = await result.current.prepare(files, 'cf', null); }
      catch (e) { error = e; }
    });
    return { ready: ready ?? [], error };
  }

  it('refuses a DIFFERENT filename whose content already exists in the folder', async () => {
    const body = 'identical-bytes';
    const listed = [doc({ originalName: 'report.pdf', sizeBytes: body.length, sha256: sha256hex(body) })];
    const out = await run([new File([body], 'another-name.pdf')], listed);
    expect(out.error).toBeInstanceOf(Error);
    expect(String(out.error!)).toMatch(/Duplicate file detected/);
    expect(out.ready).toEqual([]);
  });

  it('does NOT refuse a same-size file with DIFFERENT content (no false positive)', async () => {
    const a = 'aaaa';
    const b = 'bbbb'; // same size (4) as a, different content
    const listed = [doc({ originalName: 'a.pdf', sizeBytes: a.length, sha256: sha256hex(a) })];
    const out = await run([new File([b], 'b.pdf')], listed);
    expect(out.error).toBeNull();
    expect(out.ready.map((f) => f.name)).toEqual(['b.pdf']);
  });

  it('catches a duplicate EARLIER IN THE SAME BATCH (identical content, two names)', async () => {
    const body = 'same';
    const listed: DocumentResponse[] = []; // nothing pre-existing in the folder
    const out = await run([new File([body], 'one.pdf'), new File([body], 'two.pdf')], listed);
    expect(out.error).toBeInstanceOf(Error);
    expect(String(out.error!)).toMatch(/Duplicate file detected/);
  });
});

