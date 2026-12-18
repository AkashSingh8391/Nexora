import { useEffect, useState } from 'react';

export type OfficeKind = 'docx' | 'xlsx' | 'pptx';

// Run Office layout engines in an opaque origin. Only the document bytes
// enter the sandbox, with no access to cookies, remote assets or navigation of the host.
async function frameSource(kind: 'docx' | 'pptx') {
  const engine = kind === 'docx'
    ? (await import('jszip/dist/jszip.min.js?raw')).default + ';\n' +
      (await import('../../../node_modules/docx-preview/dist/docx-preview.min.js?raw')).default
    : (await import('pptx-preview/dist/pptx-preview.umd.js?raw')).default;
  const nonce = crypto.randomUUID();
  return `<!doctype html><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-${nonce}'; style-src 'unsafe-inline'; img-src data: blob:; font-src data: blob:; media-src data: blob:; base-uri 'none'">
    <style>body{margin:0;font:14px system-ui;background:#f6f5fa}#status{padding:16px}</style>
    <div id="status">Loading preview...</div><div id="page"></div>
    <script nonce="${nonce}">${engine.replace(/<\/script/gi, '<\\/script')}</script>
    <script nonce="${nonce}">
    document.addEventListener('click', e => { if(e.target.closest('a')) e.preventDefault() });
    addEventListener('message', async e => {
      if(e.source !== parent || !(e.data instanceof ArrayBuffer)) return;
      const page = document.getElementById('page'), msg = document.getElementById('status');
      try {
        ${kind === 'docx'
          ? 'await docx.renderAsync(e.data,page,null,{useBase64URL:true,renderAltChunks:false})'
          : 'await pptxPreview.init(page,{width:Math.max(innerWidth-24,320),height:Math.max(innerHeight-24,300)}).preview(e.data)'};
        msg.remove();
      } catch { msg.textContent = 'Unable to display this file. Check the format or try another version.' }
    });
    </script>`;
}

export default function OfficePreview({blob, kind, fileName}: {blob: Blob; kind: OfficeKind; fileName: string}) {
  const [source, setSource] = useState('');
  const [sheets, setSheets] = useState<Record<string, unknown> | null>(null);
  const [sheetName, setSheetName] = useState('');
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    setError(null);
    setSource('');
    setSheets(null);
    const load = async () => {
      if (kind !== 'xlsx') {
        const html = await frameSource(kind);
        if (live) setSource(html);
        return;
      }
      const XLSX = await import('xlsx');
      const csv = /\.csv$/i.test(fileName) || blob.type.startsWith('text/csv');
      const wb = csv ? XLSX.read(await blob.text(), {type:'string', raw:true})
        : XLSX.read(await blob.arrayBuffer(), {type:'array'});
      if (!live) return;
      setSheets(Object.fromEntries(wb.SheetNames.map(name => [name,
        XLSX.utils.sheet_to_json(wb.Sheets[name], {header:1, defval:null, raw:false})])));
      setSheetName(wb.SheetNames[0] ?? '');
    };
    void load().catch(() => { if (live) setError('Unable to display this document.'); });
    return () => { live = false; };
  }, [blob, kind, fileName]);

  if (error) return <p role="alert">{error}</p>;
  if (kind !== 'xlsx') return source ? (
    <iframe title={fileName} sandbox="allow-scripts" srcDoc={source} className="w-full h-[72vh] border-0"
      onLoad={async e => {
        const win = e.currentTarget.contentWindow;
        const data = await blob.arrayBuffer();
        win?.postMessage(data, '*', [data]);
      }} />
  ) : <p>Loading preview...</p>;
  if (!sheets) return <p>Loading spreadsheet...</p>;
    const names = sheets ? Object.keys(sheets) : [];
    const grid = sheets ? (sheets[sheetName] as Array<unknown[]> | null) : null;
    return (
      <div className="bg-white rounded-md border border-slate-200 max-w-4xl mx-auto overflow-auto">
        <div className="flex border-b border-slate-200 bg-slate-50 sticky top-0">
          {names.map((n) => (
            <button
              key={n}
              type="button"
              className={`px-3 py-1.5 text-sm ${n === sheetName ? 'bg-white border-b-2 border-indigo-500 font-medium' : 'text-slate-500 hover:bg-slate-100'}`}
              onClick={() => setSheetName(n)}
            >
              {n}
            </button>
          ))}
        </div>
        {grid && grid.length > 0 ? (
          <table className="text-xs">
            <tbody>
              {grid.map((row, i) => (
                <tr key={i}>
                  {(row as unknown[]).map((cell, j) => (
                    <td key={j} className="border border-slate-100 px-2 py-1 whitespace-nowrap text-slate-700">
                      {cell == null ? '' : String(cell)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        ) : (
          <p className="p-4 text-sm text-slate-500">{error ?? 'Empty sheet.'}</p>
        )}
      </div>
    );
}
