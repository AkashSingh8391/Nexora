import { describe, expect, it } from 'vitest';
import { prepareArchive } from './ArchivePicker';

describe('Archive preparation', () => {
  it('preserves paths even when filenames match', async () => {
    const file = new File(['hello'], 'bill.txt');
    const paths = ['NAS/2024/bill.txt', 'NAS/2025/bill.txt'];
    const result = await prepareArchive(paths.map(path=>({file,path})));
    expect((await prepareArchive(result.archive)).paths).toEqual(paths);
  });
  it('rejects unreadable archives and empty folders', async () => {
    await expect(prepareArchive(new File(['bad'], 'x.zip'))).rejects.toThrow();
    await expect(prepareArchive([])).rejects.toThrow('no files');
  });
  it('rejects unsafe paths', async () => {
    await expect(prepareArchive([{file:new File(['a'],'a'),path:'../a'}])).rejects.toThrow('Invalid archive path');
  });
});
