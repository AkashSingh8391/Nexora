/**
 * One-shot build: figma/07-CLIENT-BRIEF.md → figma/Haawks_Sprint01_DesignSystem_ClientBrief.pdf
 *
 * 1. Render each Mermaid diagram to a standalone .svg using headless Edge as a
 *    DOM host (mermaid v11 needs a real DOM; bundle lives in figma/vendor/).
 *    --virtual-time-budget lets the async render finish before --dump-dom.
 * 2. Build a print-styled HTML with diagrams embedded as <img> (no JS at
 *    print time → deterministic output).
 * 3. Print that HTML to PDF with headless Edge --print-to-pdf.
 *
 * Run from anywhere:  node "figma/pdf/build-pdf.js"
 * Requires: headless Microsoft Edge + figma/vendor/mermaid.min.js.
 */
const fs = require('fs');
const path = require('path');
const { execSync } = require('child_process');

const REPO = path.resolve(__dirname, '..', '..');
const BRIEF = path.join(REPO, 'figma', '07-CLIENT-BRIEF.md');
const VENDOR = path.join(REPO, 'figma', 'vendor', 'mermaid.min.js');
const OUTDIR = path.join(REPO, 'figma', 'pdf');
const HTML = path.join(OUTDIR, 'client-brief.html');
const PDF = path.join(REPO, 'figma', 'Haawks_Sprint01_DesignSystem_ClientBrief.pdf');
const EDGE = 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe';

const fileUrl = (p) => 'file:///' + p.replace(/\\/g, '/').replace('X:', 'x:').toLowerCase();

function extractBlocks(md) {
  return [...md.matchAll(/```mermaid\n([\s\S]*?)```/g)].map((m) => m[1]);
}

// Reverse the entity-escaping the DOM applies when we read <title> back out.
function unescapeHtml(s) {
  return s
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

// ── minimal markdown → print HTML (tailored to this brief's structure) ────
function mdInline(s) {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/`([^`]+)`/g, '<code>$1</code>')
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/\[([^\]]+)\]\(([^)]+)\)/g, '<a href="$2">$1</a>');
}

function renderToHtml(md) {
  const lines = md.split('\n');
  const out = [];
  let i = 0;
  let mermaidIdx = 0;

  while (i < lines.length) {
    const line = lines[i];

    if (line.startsWith('# ')) {
      out.push(`<h1>${mdInline(line.slice(2))}</h1>`);
      i++;
    } else if (line.startsWith('## ')) {
      out.push(`<h2>${mdInline(line.slice(3))}</h2>`);
      i++;
    } else if (line.startsWith('### ')) {
      out.push(`<h3>${mdInline(line.slice(4))}</h3>`);
      i++;
    } else if (/^---+\s*$/.test(line)) {
      out.push('<hr/>');
      i++;
    } else if (line.startsWith('```mermaid')) {
      i++;
      while (i < lines.length && !lines[i].startsWith('```')) i++;
      i++; // closing fence
      out.push(`<!--MERMAID:${mermaidIdx}-->`);
      mermaidIdx++;
    } else if (line.startsWith('```text') || line.startsWith('```')) {
      i++;
      const body = [];
      while (i < lines.length && !lines[i].startsWith('```')) body.push(lines[i++]);
      i++;
      out.push(`<pre class="ascii">${mdInline(body.join('\n'))}</pre>`);
    } else if (line.trim().startsWith('|')) {
      const table = [];
      while (i < lines.length && lines[i].trim().startsWith('|')) table.push(lines[i++]);
      const parse = (r) => r.split('|').slice(1, -1).map((c) => c.trim());
      const rows = table.filter((r) => !/^\s*\|(?:\s*[:\- ]+|\s*)+\|\s*$/.test(r));
      const head = parse(rows[0] || '');
      const rest = rows.slice(1);
      out.push(
        `<table><thead><tr>${head.map((c) => `<th>${mdInline(c)}</th>`).join('')}</tr></thead>` +
          `<tbody>${rest.map((r) => `<tr>${parse(r).map((c) => `<td>${mdInline(c)}</td>`).join('')}</tr>`).join('')}</tbody></table>`
      );
    } else if (/^\s*\d+\.\s/.test(line) || /^\s*-\s/.test(line)) {
      const ordered = /^\s*\d+\.\s/.test(line);
      const list = [];
      while (i < lines.length && (/^\s*\d+\.\s/.test(lines[i]) || /^\s*-\s/.test(lines[i]))) list.push(lines[i++]);
      const items = list.map((li) => `<li>${mdInline(li.replace(/^\s*(?:\d+\.|-)\s+/, ''))}</li>`).join('');
      out.push(ordered ? `<ol>${items}</ol>` : `<ul>${items}</ul>`);
    } else if (line.trim() === '') {
      i++;
    } else {
      const para = [line];
      i++;
      while (i < lines.length && lines[i].trim() !== '' && !/^(#{1,3}\s|---|\||\d+\.\s|-\s|```)/.test(lines[i])) {
        para.push(lines[i]);
        i++;
      }
      out.push(`<p>${mdInline(para.join(' '))}</p>`);
    }
  }
  return out.join('\n');
}

function buildHtml(md) {
  let body = renderToHtml(md);
  body = body.replace(/<!--MERMAID:(\d+)-->/g, (m, idx) =>
    `<figure class="diagram"><img src="diagram-${Number(idx) + 1}.svg" alt="diagram ${Number(idx) + 1}" loading="eager"/>` +
    `<figcaption>Diagram ${Number(idx) + 1} — ${Number(idx) === 0 ? 'system map' : 'end-to-end journey'}</figcaption></figure>`
  );
  return `<!doctype html>
<html>
<head>
<meta charset="utf-8"/>
<title>Haawks Decloud — Sprint 01 Design System · Client Brief</title>
<style>
  :root { --ink:#0f172a; --mut:#64748b; --line:#e2e8f0; --brand:#1a56db; }
  * { box-sizing:border-box; }
  body { font-family:'Segoe UI', Inter, system-ui, -apple-system, sans-serif; color:var(--ink); max-width:880px;
         margin:0 auto; padding:24px 20px 48px; font-size:12.5px; line-height:1.55; }
  h1 { font-size:24px; line-height:1.25; border-bottom:3px solid var(--brand); padding-bottom:8px; margin-top:0; }
  h2 { font-size:17px; margin-top:28px; color:#0c2d6b; border-bottom:1px solid var(--line); padding-bottom:4px; }
  h3 { font-size:13.5px; margin-top:18px; color:#334155; }
  table { border-collapse:collapse; width:100%; margin:10px 0; font-size:11.5px; }
  th, td { border:1px solid var(--line); padding:5px 8px; text-align:left; vertical-align:top; }
  th { background:#f8fafc; font-weight:600; color:#334155; }
  code { font-family:'Cascadia Code','JetBrains Mono',Consolas,monospace; background:#f1f5f9; border-radius:3px;
         padding:0 4px; font-size:11px; }
  pre.ascii { background:#f8fafc; border:1px solid var(--line); border-radius:6px; padding:12px;
              font-family:'Cascadia Code','JetBrains Mono',Consolas,monospace; font-size:10.5px;
              line-height:1.4; white-space:pre; overflow-x:auto; }
  figure.diagram { margin:16px 0; text-align:center; break-inside:avoid; }
  figure.diagram img { max-width:100%; height:auto; border:1px solid var(--line); border-radius:8px; background:#fff; }
  figcaption { font-size:10.5px; color:var(--mut); margin-top:6px; }
  hr { border:0; border-top:1px solid var(--line); margin:22px 0; }
  a { color:var(--brand); text-decoration:none; }
  li { margin:3px 0; }
  @page { size:A4; margin:14mm 12mm; }
</style>
</head>
<body>
${body}
</body>
</html>`;
}

// ── diagram → standalone SVG (headless Edge as DOM host, virtual-time) ───
function renderDiagramToSvg(def, n) {
  const page = path.join(OUTDIR, `.render-${n}.html`);
  fs.writeFileSync(
    page,
    `<!doctype html><html><head><meta charset="utf-8"/>
<script src="${fileUrl(VENDOR)}"></script>
</head><body style="margin:0;background:#fff">
<div id="m"></div>
<script>
  const DEF = ${JSON.stringify(def)};
  mermaid.initialize({ startOnLoad: false, theme: 'default', securityLevel: 'loose', fontFamily: 'Segoe UI, sans-serif' });
  // Pass the rendered SVG back through document.title — no DOM manipulation in
  // the callback (a null #m node is not our problem this way).
  mermaid.render('m', DEF).then(function (r) {
    document.title = 'SVG::' + r.svg;
  }).catch(function (e) {
    document.title = 'FAIL ' + (e && e.message ? e.message : String(e));
  });
</script>
</body></html>`,
    'utf8'
  );
  // virtual-time-budget advances the async mermaid.render() to completion,
  // then --dump-dom prints the resulting DOM (which now contains the <svg>).
  const dump = execSync(
    `"${EDGE}" --headless=new --disable-gpu --no-sandbox --virtual-time-budget=15000 --dump-dom "${fileUrl(page)}"`,
    { stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 * 1024 * 1024 }
  ).toString();
  fs.unlinkSync(page);
  // The svg is returned through document.title (HTML-escaped), so pull it from
  // the <title> tag in the dump and unescape.
  const t = dump.match(/<title>SVG::([\s\S]*?)<\/title>/);
  if (!t) {
    const fail = dump.match(/<title>FAIL ([\s\S]{0,400}?)(?:<\/title>|$)/);
    throw new Error(`diagram ${n} did not render: ${fail ? unescapeHtml(fail[1]) : 'no SVG:: title in DOM dump'}`);
  }
  const svg = unescapeHtml(t[1]);
  // Ensure it is standalone (namespace + font fallback for the <img> embed).
  return svg.replace('<svg', `<svg xmlns="http://www.w3.org/2000/svg" style="font-family:'Segoe UI',Inter,sans-serif"`);
}

async function main() {
  fs.mkdirSync(OUTDIR, { recursive: true });
  const md = fs.readFileSync(BRIEF, 'utf8');
  const diagrams = extractBlocks(md);
  if (diagrams.length === 0) throw new Error('no mermaid blocks found in the brief');

  for (let n = 0; n < diagrams.length; n++) {
    const svg = renderDiagramToSvg(diagrams[n], n);
    fs.writeFileSync(path.join(OUTDIR, `diagram-${n + 1}.svg`), svg, 'utf8');
    console.log(`diagram-${n + 1}.svg  (${svg.length} bytes)`);
  }

  fs.writeFileSync(HTML, buildHtml(md), 'utf8');
  console.log(`HTML: ${HTML}`);

  execSync(
    `"${EDGE}" --headless=new --disable-gpu --no-sandbox --no-pdf-header-footer ` +
      `--print-to-pdf="${PDF}" "${fileUrl(HTML)}"`,
    { stdio: 'inherit' }
  );

  if (fs.existsSync(PDF)) {
    console.log(`PDF OK: ${PDF} (${(fs.statSync(PDF).size / 1024).toFixed(1)} KB)`);
  } else {
    throw new Error('PDF not produced — inspect the Edge output above');
  }
}

if (require.main === module) {
  main().catch((e) => {
    console.error(e.message);
    process.exit(1);
  });
}
