/**
 * Haawks Decloud — Figma plugin: Sprint 01 design system (FINAL, deterministic).
 *
 * Layout contract (the only thing that makes this build reliable):
 *   - Plain frames. NO auto-layout, NO clipping, NO combineAsVariants.
 *   - Every node: set size/style first, APPEND to parent, THEN set x/y
 *     (a parentless node's x/y are page-relative — the source of the earlier
 *      scattered-swatches bug).
 *   - Sections stack top-to-bottom with a cursor; height is set explicitly.
 *
 * Sections:
 *   1 Design Tokens (reference)   4 Inputs & Form Controls
 *   2 Button (manual grid)        5 Table — Audit Events
 *   3 Badge (manual row)          6 Modal (destructive)
 *   7 Toasts                      8 Banners
 *   9 Empty · Loading · Progress · Tabs
 *
 * If the Variables API exists in this build it also imports the "haawks"
 * collection; otherwise the token card carries the values (Tokens Studio +
 * 01-DESIGN-SYSTEM/tokens.json is the variable import path).
 *
 * Run: Figma Desktop → Plugins → Development → "Haawks Tokens Import" → Run
 * manifest: documentAccess "full-document". Idempotent: re-runs wipe the page.
 */

const TOKENS = {
  color: {
    brand: { '50': '#EFF4FF', '100': '#DBE7FF', '500': '#3B82F6', '600': '#1A56DB', '900': '#0C2D6B' },
    slate: { '50': '#F8FAFC', '100': '#F1F5F9', '200': '#E2E8F0', '400': '#94A3B8', '500': '#64748B', '600': '#475569', '700': '#334155', '900': '#0F172A' },
    status: { success: '#16A34A', warning: '#D97706', danger: '#DC2626', info: '#0284C7' },
    surface: { canvas: '#F8FAFC', card: '#FFFFFF', subtle: '#F1F5F9' },
    text: { primary: '#0F172A', secondary: '#475569', muted: '#64748B', 'on-brand': '#FFFFFF' },
    border: { default: '#E2E8F0', strong: '#94A3B8', focus: '#3B82F6' },
  },
  space: { '1': 4, '2': 8, '3': 12, '4': 16, '5': 20, '6': 24, '8': 32, '10': 40, '12': 48, '16': 64 },
  radius: { sm: 4, md: 6, lg: 8, full: 9999 },
  sizing: {
    shell: { sidebar: 240, 'content-max': 896, 'content-padding': 24, 'icon-rail': 64 },
    control: { 'height-sm': 32, 'height-md': 36, 'height-lg': 44 },
  },
  typography: { fontFamily: 'Inter', fontWeight: { regular: 400, medium: 500, semibold: 600 } },
  motion: { duration: { fast: 120, base: 200 }, easing: { standard: 'cubic-bezier(0.4, 0, 0.2, 1)' } },
  breakpoint: { md: 768, lg: 1024 },
};

const COLLECTION_NAME = 'haawks';
const PAGE_NAME = 'Haawks Tokens & Components';
const HOLDER_W = 760;
const CONTENT_W = 712;
const PAD = 24;
const GAP = 20;

// ── low-level helpers ───────────────────────────────────────────────────────
function hexToRgb(hex) {
  const h = hex.replace('#', '').toUpperCase();
  return {
    r: parseInt(h.slice(0, 2), 16) / 255,
    g: parseInt(h.slice(2, 4), 16) / 255,
    b: parseInt(h.slice(4, 6), 16) / 255,
  };
}
function solid(hex) {
  const c = hexToRgb(hex);
  return [{ type: 'SOLID', color: { r: c.r, g: c.g, b: c.b }, opacity: 1 }];
}
// Sync surface (full-document) first, async names as fallback.
function pick(obj, syncName, asyncName) {
  if (obj && typeof obj[syncName] === 'function') return (...a) => obj[syncName](...a);
  if (obj && typeof obj[asyncName] === 'function') return (...a) => obj[asyncName](...a);
  return null;
}
const node = (syncName, asyncName) => pick(figma, syncName, asyncName);

// ── nodes: size → append → position (order matters) ───────────────────────
async function addText(ctx, parent, str, font, size, color, x, y) {
  const t = await ctx.mkText();
  t.fontName = font;
  t.characters = str;
  t.fills = solid(color);
  parent.appendChild(t); // append BEFORE positioning
  t.fontSize = size; // Inter loaded via loadFont, so this applies cleanly
  t.x = x;
  t.y = y;
  return t;
}

async function addRect(ctx, parent, w, h, opts) {
  const r = await ctx.mkFrame();
  r.resize(w, h);
  r.cornerRadius = opts.r == null ? 0 : opts.r;
  r.fills = opts.fill != null ? solid(opts.fill) : [];
  r.strokes = opts.border != null ? solid(opts.border) : [];
  r.strokeWeight = 1;
  r.clipsContent = false;
  if (opts.shadow) {
    r.effects = [
      {
        type: 'DROP_SHADOW',
        color: { r: 0.058, g: 0.09, b: 0.164, a: opts.shadow },
        offset: { x: 0, y: 8 },
        radius: 16,
        spread: -2,
        visible: true,
        blendMode: 'NORMAL',
      },
    ];
  }
  parent.appendChild(r); // append BEFORE positioning
  r.x = opts.x != null ? opts.x : 0;
  r.y = opts.y != null ? opts.y : 0;
  return r;
}

async function addCard(ctx, parent, name, w, h) {
  const c = await addRect(ctx, parent, w, h, { fill: '#FFFFFF', border: '#E2E8F0', r: 8 });
  c.name = name;
  await addText(ctx, c, name, ctx.med, 14, '#0C2D6B', 16, 12);
  return c;
}

// ── variables (only if the build exposes the API) ───────────────────────────
function variableSpecs() {
  const specs = [];
  for (const g of Object.keys(TOKENS.color))
    for (const k of Object.keys(TOKENS.color[g])) specs.push({ n: `color/${g}/${k}`, type: 'color', value: TOKENS.color[g][k] });
  for (const k of Object.keys(TOKENS.space)) specs.push({ n: `space/${k}`, type: 'number', value: TOKENS.space[k] });
  for (const k of Object.keys(TOKENS.radius)) specs.push({ n: `radius/${k}`, type: 'number', value: TOKENS.radius[k] });
  for (const g of Object.keys(TOKENS.sizing))
    for (const k of Object.keys(TOKENS.sizing[g])) specs.push({ n: `sizing/${g}/${k}`, type: 'number', value: TOKENS.sizing[g][k] });
  specs.push({ n: 'typography/fontFamily', type: 'string', value: TOKENS.typography.fontFamily });
  for (const k of Object.keys(TOKENS.typography.fontWeight)) specs.push({ n: `typography/fontWeight/${k}`, type: 'number', value: TOKENS.typography.fontWeight[k] });
  for (const k of Object.keys(TOKENS.motion.duration)) specs.push({ n: `motion/duration/${k}`, type: 'number', value: TOKENS.motion.duration[k] });
  specs.push({ n: 'motion/easing/standard', type: 'string', value: TOKENS.motion.easing.standard });
  for (const k of Object.keys(TOKENS.breakpoint)) specs.push({ n: `breakpoint/${k}`, type: 'number', value: TOKENS.breakpoint[k] });
  return specs;
}

async function tryImportVariables() {
  const vs = figma.variables;
  if (!vs) return { ok: false, why: 'figma.variables not exposed in this build — import tokens.json via Tokens Studio instead' };
  const getColl = pick(vs, 'getVariableCollections', 'getVariableCollectionsAsync');
  const createColl = pick(vs, 'createVariableCollection', 'createVariableCollectionAsync');
  const createVar = pick(vs, 'createVariable', 'createVariableAsync');
  const getFor = pick(vs, 'getVariablesForCollection', 'getVariablesForCollectionAsync');
  if (!getColl || !createColl || !createVar || !getFor) {
    return { ok: false, why: `figma.variables exposes [${Object.keys(vs).join(', ')}] — import via Tokens Studio` };
  }
  const specs = variableSpecs();
  const collections = await getColl();
  let coll = collections.find((c) => c.name === COLLECTION_NAME);
  if (!coll) coll = await createColl(COLLECTION_NAME);
  const existing = new Set((await getFor(coll.id)).map((v) => v.name));
  let created = 0;
  for (const s of specs) {
    if (existing.has(s.n)) continue;
    const value = s.type === 'color' ? hexToRgb(s.value) : s.type === 'number' ? s.value : String(s.value);
    await createVar(s.n, coll.id, value);
    created++;
  }
  return { ok: true, created, total: specs.length };
}

// ── fonts ───────────────────────────────────────────────────────────────────
async function loadFonts() {
  async function pickFont(tries) {
    for (const f of tries) {
      try {
        await figma.loadFontAsync(f);
        return f;
      } catch (e) {
        /* next */
      }
    }
    throw new Error('Could not load Inter. Run Figma font sync, then re-run.');
  }
  const reg = await pickFont([
    { family: 'Inter', style: 'Regular' },
    { family: 'Roboto', style: 'Regular' },
  ]);
  const med = await pickFont([
    { family: 'Inter', style: 'Medium' },
    reg,
  ]);
  const mono = await pickFont([
    { family: 'JetBrains Mono', style: 'Regular' },
    reg,
  ]);
  return { reg, med, mono };
}

// ── page (dedicated, wiped on every run) ───────────────────────────────────
async function getPage() {
  if (typeof figma.createPage === 'function') {
    let page = figma.root.children.find((c) => c.type === 'PAGE' && c.name === PAGE_NAME);
    if (!page) {
      page = figma.createPage();
      page.name = PAGE_NAME;
    }
    figma.currentPage = page;
    return page;
  }
  let page = null;
  try {
    page = figma.root.findPage ? figma.root.findPage(PAGE_NAME) || null : null;
  } catch (e) {
    page = null;
  }
  if (!page) {
    const createPage = pick(figma, null, 'createPageAsync');
    if (!createPage) throw new Error('Neither createPage nor createPageAsync available in this build.');
    page = await createPage();
    page.name = PAGE_NAME;
  }
  if (typeof figma.setCurrentPageAsync === 'function') await figma.setCurrentPageAsync(page);
  return page;
}

// ── 1. design tokens ────────────────────────────────────────────────────────
async function buildTokens(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Design Tokens (reference)', CONTENT_W, 560);
  const groups = ['brand', 'slate', 'status', 'surface', 'text', 'border'];
  const rowTop = { brand: 44, slate: 112, status: 180, surface: 248, text: 316, border: 384 };
  const swatch = 34;
  const gap = 54;

  for (const g of groups) {
    const items = TOKENS.color[g];
    await addText(ctx, c, g, ctx.reg, 10, '#64748B', 16, rowTop[g] - 2);
    let i = 0;
    for (const key of Object.keys(items)) {
      const hex = items[key];
      const x = 90 + i * gap;
      await addRect(ctx, c, swatch, swatch, { fill: hex, border: hex.toUpperCase() === '#FFFFFF' ? '#E2E8F0' : null, r: 6, x, y: rowTop[g] });
      await addText(ctx, c, `${g}/${key}`, ctx.reg, 9, '#475569', x, rowTop[g] + swatch + 4);
      i++;
    }
  }

  await addRect(ctx, c, 640, 1, { fill: '#E2E8F0', x: 16, y: 440 });
  const lines = [
    'Spacing      1=4  2=8  3=12  4=16  5=20  6=24  8=32  10=40  12=48  16=64 (px)',
    'Radius       sm=4  md=6  lg=8  full=9999 (px)',
    'Shell        sidebar=240  content-max=896  content-padding=24  icon-rail=64 (px)',
    'Control      height sm=32  md=36  lg=44 (px)',
    'Type         Inter  400 / 500 / 600 · mono = JetBrains Mono',
    'Motion       fast=120ms  base=200ms  ease=cubic-bezier(0.4,0,0.2,1)',
    'Breakpoints  md=768px  lg=1024px',
  ];
  await addText(ctx, c, lines.join('\n'), ctx.reg, 11, '#475569', 16, 458);
  return c;
}

// ── 2. button grid (manual placement; no combineAsVariants) ────────────────
const BUTTONS = {
  primary: { hex: '#1A56DB', text: 'Sign in', fg: '#FFFFFF' },
  secondary: { hex: '#FFFFFF', border: '#E2E8F0', text: 'Secondary', fg: '#334155' },
  ghost: { hex: null, text: 'Ghost', fg: '#475569' },
  danger: { hex: '#DC2626', text: 'Delete', fg: '#FFFFFF' },
  success: { hex: '#16A34A', text: 'Confirm', fg: '#FFFFFF' },
  disabled: { hex: '#F1F5F9', text: 'Disabled', fg: '#94A3B8' },
};
const SIZES = { sm: [96, 32, 13], md: [120, 36, 14], lg: [144, 44, 15] };

async function addButton(ctx, parent, variant, size, x, y) {
  const [w, h, fs] = SIZES[size];
  const conf = BUTTONS[variant];
  const comp = await ctx.mkComp();
  comp.name = `Button/${variant}/${size}`;
  comp.resize(w, h);
  comp.cornerRadius = 6;
  comp.fills = conf.hex ? solid(conf.hex) : [];
  comp.strokes = conf.border ? solid(conf.border) : [];
  comp.strokeWeight = 1;
  parent.appendChild(comp); // append BEFORE positioning
  comp.x = x;
  comp.y = y;
  const t = await ctx.mkText();
  t.fontName = ctx.med;
  t.characters = conf.text;
  t.fills = solid(conf.fg);
  comp.appendChild(t);
  t.fontSize = fs;
  t.x = 14;
  t.y = (h - fs) / 2;
  try {
    comp.variantProperties = { Variant: variant, Size: size };
  } catch (e) {
    /* getter-only in this build — the visual grid is the deliverable */
  }
  return comp;
}

async function buildButtons(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Button — 6 variants × 3 sizes', CONTENT_W, 230);
  await addText(ctx, c, 'Variants (md)', ctx.reg, 10, '#94A3B8', 16, 40);
  let x = 16;
  for (const v of Object.keys(BUTTONS)) {
    await addButton(ctx, c, v, 'md', x, 56);
    x += SIZES.md[0] + 16;
  }
  await addText(ctx, c, 'Sizes (primary)', ctx.reg, 10, '#94A3B8', 16, 120);
  let sx = 16;
  for (const s of ['sm', 'md', 'lg']) {
    const [w, h] = SIZES[s];
    await addButton(ctx, c, 'primary', s, sx, 136);
    await addText(ctx, c, s, ctx.reg, 9, '#94A3B8', sx + 4, 136 + h + 4);
    sx += w + 24;
  }
  await addText(ctx, c, 'To make a component set: select all buttons here → right-click → “Create component set”.', ctx.reg, 10, '#0284C7', 16, 200);
  return c;
}

// ── 3. badge row ────────────────────────────────────────────────────────────
async function buildBadges(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Badge — 6 tones', CONTENT_W, 120);
  const tones = {
    default: { bg: '#F1F5F9', fg: '#475569', label: 'End User' },
    success: { bg: '#DCFCE7', fg: '#166534', label: 'ACTIVE' },
    warning: { bg: '#FEF3C7', fg: '#92400E', label: 'PENDING' },
    danger: { bg: '#FEE2E2', fg: '#B91C1C', label: 'SUSPENDED' },
    info: { bg: '#E0F2FE', fg: '#075985', label: 'Client' },
    brand: { bg: '#DBE7FF', fg: '#0C2D6B', label: 'Firm Admin' },
  };
  let x = 16;
  for (const tone of Object.keys(tones)) {
    const t = tones[tone];
    const comp = await ctx.mkComp();
    comp.name = `Badge/${tone}`;
    comp.resize(112, 26);
    comp.cornerRadius = 9999;
    comp.fills = solid(t.bg);
    comp.strokes = [];
    c.appendChild(comp); // append BEFORE positioning
    comp.x = x;
    comp.y = 56;
    const label = await ctx.mkText();
    label.fontName = ctx.reg;
    label.characters = t.label;
    label.fills = solid(t.fg);
    comp.appendChild(label);
    label.fontSize = 11;
    label.x = 30;
    label.y = 6;
    try {
      comp.variantProperties = { Tone: tone };
    } catch (e) {
      /* getter-only */
    }
    x += 116;
  }
  await addText(ctx, c, 'To make a component set: select all badges here → right-click → “Create component set”.', ctx.reg, 10, '#0284C7', 16, 96);
  return c;
}

// ── 4. inputs & form controls ──────────────────────────────────────────────
async function buildInputs(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Inputs & Form Controls', CONTENT_W, 330);

  // row 1: four fields
  const fields = [
    { x: 16, w: 150, label: 'Email *', value: 'you@firm.co.uk', ph: false, variant: 'default' },
    { x: 180, w: 150, label: 'Password *', value: '••••••••', ph: false, variant: 'focus' },
    { x: 344, w: 150, label: 'Firm name', value: '', error: '⚠ Required field', variant: 'error' },
    { x: 508, w: 150, label: 'Company №', value: 'OC881234', ph: false, variant: 'disabled' },
  ];
  for (const f of fields) {
    await addText(ctx, c, f.label, ctx.reg, 11, '#334155', f.x, 44);
    await addRect(ctx, c, f.w, 36, {
      fill: f.variant === 'disabled' ? '#F1F5F9' : '#FFFFFF',
      border: f.variant === 'error' ? '#DC2626' : f.variant === 'focus' ? '#3B82F6' : '#CBD5E1',
      r: 6,
      x: f.x,
      y: 60,
    });
    await addText(ctx, c, f.value || 'placeholder', ctx.reg, 13, f.value ? '#0F172A' : '#94A3B8', f.x + 10, 73);
    if (f.error) await addText(ctx, c, f.error, ctx.reg, 11, '#DC2626', f.x, 100);
  }

  // row 2: OTP
  await addText(ctx, c, 'OTP — mono cells, auto-advance', ctx.reg, 10, '#94A3B8', 16, 130);
  for (let i = 0; i < 6; i++) {
    await addRect(ctx, c, 36, 40, {
      fill: '#FFFFFF',
      border: i < 2 ? '#1A56DB' : '#CBD5E1',
      r: 6,
      x: 16 + i * 42,
      y: 146,
    });
    if (i < 2) await addText(ctx, c, String(i), ctx.mono, 15, '#0F172A', 28 + i * 42, 158);
  }
  await addText(ctx, c, 'resend in 0:42', ctx.reg, 10, '#94A3B8', 300, 162);

  // row 3: checkbox / radio / toggle
  await addText(ctx, c, 'Checkbox / Radio / Toggle', ctx.reg, 10, '#94A3B8', 16, 210);
  await addRect(ctx, c, 16, 16, { fill: '#1A56DB', r: 4, x: 16, y: 226 });
  await addText(ctx, c, '✓', ctx.reg, 11, '#FFFFFF', 20, 227);
  await addRect(ctx, c, 16, 16, { fill: '#FFFFFF', border: '#CBD5E1', r: 4, x: 40, y: 226 });
  await addRect(ctx, c, 16, 16, { fill: '#FFFFFF', border: '#1A56DB', r: 9999, x: 160, y: 226 });
  await addRect(ctx, c, 8, 8, { fill: '#1A56DB', r: 9999, x: 164, y: 230 });
  await addRect(ctx, c, 16, 16, { fill: '#FFFFFF', border: '#CBD5E1', r: 9999, x: 184, y: 226 });
  await addRect(ctx, c, 36, 20, { fill: '#1A56DB', r: 9999, x: 280, y: 226 });
  await addRect(ctx, c, 16, 16, { fill: '#FFFFFF', r: 9999, x: 298, y: 228 });
  await addRect(ctx, c, 36, 20, { fill: '#E2E8F0', r: 9999, x: 324, y: 226 });
  await addRect(ctx, c, 16, 16, { fill: '#FFFFFF', r: 9999, x: 326, y: 228 });

  // row 4: selects
  await addText(ctx, c, 'Selects', ctx.reg, 10, '#94A3B8', 16, 270);
  for (const [i, label] of [['Role', 'Firm Admin'], ['Retention class', 'Standard 7y']].entries()) {
    const sx = 16 + i * 316;
    await addText(ctx, c, label[0], ctx.reg, 11, '#334155', sx, 284);
    await addRect(ctx, c, 300, 36, { fill: '#FFFFFF', border: '#CBD5E1', r: 6, x: sx, y: 300 });
    await addText(ctx, c, label[1], ctx.reg, 13, '#0F172A', sx + 10, 313);
    await addText(ctx, c, '▾', ctx.reg, 12, '#64748B', sx + 282, 313);
  }
  return c;
}

// ── 5. audit table ──────────────────────────────────────────────────────────
async function buildTable(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Table — Audit Events', CONTENT_W, 240);
  const header = await addRect(ctx, c, 640, 34, { fill: '#F1F5F9', border: '#E2E8F0', r: 6, x: 16, y: 40 });
  for (const [label, x] of [['TIME', 32], ['ACTOR', 146], ['ACTION', 300], ['RESOURCE', 430], ['HASH', 546]]) {
    await addText(ctx, header, label, ctx.reg, 10, '#64748B', x, 11);
  }
  const rows = [
    { time: '13:41:02', actor: 'A. Reeves', action: 'auth.success', aBg: '#DCFCE7', aFg: '#166534', res: 'session', hash: 'a91f…3c88' },
    { time: '13:39:47', actor: 'J. Doyle', action: 'file.write', aBg: '#FEF3C7', aFg: '#92400E', res: 'client_file', hash: '0b7d…e41a' },
    { time: '13:22:10', actor: 'A. Reeves', action: 'auth.fail', aBg: '#FEE2E2', aFg: '#B91C1C', res: 'user', hash: 'c3e1…99d2' },
  ];
  let ry = 74;
  for (const r of rows) {
    await addRect(ctx, c, 640, 40, { fill: '#FFFFFF', border: '#E2E8F0', r: 0, x: 16, y: ry });
    await addText(ctx, c, r.time, ctx.reg, 12, '#475569', 32, ry + 14);
    await addText(ctx, c, r.actor, ctx.reg, 12, '#334155', 146, ry + 14);
    await addRect(ctx, c, 96, 22, { fill: r.aBg, r: 9999, x: 300, y: ry + 9 });
    await addText(ctx, c, r.action, ctx.reg, 11, r.aFg, 312, ry + 15);
    await addText(ctx, c, r.res, ctx.reg, 12, '#475569', 430, ry + 14);
    await addText(ctx, c, r.hash + ' ⧉', ctx.mono, 12, '#64748B', 546, ry + 14);
    ry += 40;
  }
  await addText(ctx, c, 'mono hash cells · copy-on-click · row click → JSON details drawer', ctx.reg, 10, '#0284C7', 16, ry + 14);
  return c;
}

// ── 6. modal ────────────────────────────────────────────────────────────────
async function buildModal(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Modal (destructive)', CONTENT_W, 280);
  const m = await addRect(ctx, c, 440, 210, { fill: '#FFFFFF', border: '#E2E8F0', r: 8, x: 16, y: 40, shadow: 0.12 });
  await addText(ctx, m, 'Suspend user?', ctx.med, 15, '#0C2D6B', 24, 20);
  await addText(ctx, m, '✕', ctx.reg, 14, '#94A3B8', 404, 20);
  await addText(ctx, m, 'J. Doyle will lose access. All sessions are revoked immediately.', ctx.reg, 13, '#475569', 24, 52);
  await addRect(ctx, m, 200, 32, { fill: '#FFFFFF', border: '#CBD5E1', r: 6, x: 24, y: 100 });
  await addText(ctx, m, 'CONFIRM', ctx.mono, 12, '#64748B', 34, 110);
  await addText(ctx, m, 'type to enable', ctx.reg, 11, '#94A3B8', 236, 110);
  const cancel = await ctx.mkComp();
  cancel.name = 'Button/secondary/md';
  cancel.resize(96, 36);
  cancel.cornerRadius = 6;
  cancel.fills = solid('#FFFFFF');
  cancel.strokes = solid('#E2E8F0');
  cancel.strokeWeight = 1;
  m.appendChild(cancel); // append BEFORE positioning
  cancel.x = 216;
  cancel.y = 150;
  const ct = await ctx.mkText();
  ct.fontName = ctx.med;
  ct.characters = 'Cancel';
  ct.fills = solid('#334155');
  cancel.appendChild(ct);
  ct.fontSize = 13;
  ct.x = 30;
  ct.y = 10;
  const del = await ctx.mkComp();
  del.name = 'Button/danger/md';
  del.resize(96, 36);
  del.cornerRadius = 6;
  del.fills = solid('#DC2626');
  del.strokes = [];
  m.appendChild(del);
  del.x = 320;
  del.y = 150;
  const dt = await ctx.mkText();
  dt.fontName = ctx.med;
  dt.characters = 'Suspend';
  dt.fills = solid('#FFFFFF');
  del.appendChild(dt);
  dt.fontSize = 13;
  dt.x = 22;
  dt.y = 10;
  await addText(ctx, c, 'backdrop slate-900 @ 40% · Escape closes · focus-trapped', ctx.reg, 10, '#0284C7', 470, 60);
  return c;
}

// ── 7. toasts ───────────────────────────────────────────────────────────────
async function buildToasts(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Toasts', CONTENT_W, 230);
  const items = [
    { accent: '#0284C7', bg: '#E0F2FE', glyph: 'i', title: 'OTP code sent', sub: 'Delivered to +44 7••• ••0123 · auto-dismiss 5s' },
    { accent: '#16A34A', bg: '#DCFCE7', glyph: '✓', title: 'Evidence pack exported', sub: '3 events · hash verified · anchor queued' },
    { accent: '#DC2626', bg: '#FEE2E2', glyph: '!', title: 'Upload failed', sub: 'No auto-dismiss · Retry · ref corr_9f3a' },
  ];
  let y = 44;
  for (const it of items) {
    await addRect(ctx, c, 360, 56, { fill: '#FFFFFF', border: '#E2E8F0', r: 8, x: 16, y, shadow: 0.08 });
    await addRect(ctx, c, 3, 56, { fill: it.accent, r: 2, x: 16, y });
    await addText(ctx, c, it.title, ctx.med, 13, '#0F172A', 40, y + 10);
    await addText(ctx, c, it.sub, ctx.reg, 11, '#64748B', 40, y + 32);
    await addText(ctx, c, '✕', ctx.reg, 12, '#94A3B8', 356, y + 8);
    y += 62;
  }
  await addText(ctx, c, 'top-right · 320 wide · 200ms in/out · max 3 · error = no auto-dismiss', ctx.reg, 10, '#0284C7', 16, y + 2);
  return c;
}

// ── 8. banners ──────────────────────────────────────────────────────────────
async function buildBanners(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Banners', CONTENT_W, 190);
  const banners = [
    { bg: '#FEF3C7', border: '#FDE68A', fg: '#92400E', text: 'Verification pending', link: 'Finish ›' },
    { bg: '#FEF2F2', border: '#FECACA', fg: '#B91C1C', text: 'Account suspended — contact your firm admin', link: 'Sign out' },
    { bg: '#FEF3C7', border: '#FDE68A', fg: '#92400E', text: 'Read-only mode — role constraint', link: '' },
  ];
  let y = 44;
  for (const b of banners) {
    await addRect(ctx, c, 640, 40, { fill: b.bg, border: b.border, r: 8, x: 16, y });
    await addText(ctx, c, '!', ctx.med, 11, '#FFFFFF', 34, y + 13);
    await addRect(ctx, c, 18, 18, { fill: b.fg === '#B91C1C' ? '#DC2626' : '#D97706', r: 9999, x: 28, y: y + 11 });
    await addText(ctx, c, b.text, ctx.reg, 13, b.fg, 56, y + 13);
    if (b.link) await addText(ctx, c, b.link, ctx.reg, 13, b.fg, 600, y + 13);
    y += 46;
  }
  return c;
}

// ── 9. empty · loading · progress · tabs ───────────────────────────────────
async function buildStates(ctx) {
  const c = await addCard(ctx, ctx.holder, 'Empty · Loading · Progress · Tabs', CONTENT_W, 380);
  const tabs = [
    ['Files', true, 16],
    ['Folders', false, 100],
    ['Clients', false, 196],
    ['Search', false, 284],
  ];
  for (const [name, active, x] of tabs) {
    await addText(ctx, c, name, active ? ctx.med : ctx.reg, 13, active ? '#0C2D6B' : '#64748B', x, 44);
    if (active) await addRect(ctx, c, 44, 2, { fill: '#1A56DB', r: 1, x, y: 64 });
  }
  // empty card
  const empty = await addRect(ctx, c, 300, 190, { fill: '#FFFFFF', border: '#E2E8F0', r: 8, x: 16, y: 84 });
  await addRect(ctx, empty, 48, 48, { fill: '#F1F5F9', r: 9999, x: 126, y: 20 });
  await addText(ctx, empty, 'No files yet', ctx.med, 15, '#0C2D6B', 105, 90);
  await addText(ctx, empty, 'Upload your first client document.', ctx.reg, 12, '#94A3B8', 84, 112);
  const ub = await ctx.mkComp();
  ub.name = 'Button/primary/sm';
  ub.resize(120, 32);
  ub.cornerRadius = 6;
  ub.fills = solid('#1A56DB');
  ub.strokes = [];
  empty.appendChild(ub); // append BEFORE positioning
  ub.x = 90;
  ub.y = 140;
  const ubt = await ctx.mkText();
  ubt.fontName = ctx.med;
  ubt.characters = 'Upload';
  ubt.fills = solid('#FFFFFF');
  ub.appendChild(ubt);
  ubt.fontSize = 13;
  ubt.x = 36;
  ubt.y = 8;
  // skeleton card
  const skel = await addRect(ctx, c, 300, 190, { fill: '#FFFFFF', border: '#E2E8F0', r: 8, x: 336, y: 84 });
  await addText(ctx, skel, 'Loading (shimmer 120ms)', ctx.reg, 12, '#94A3B8', 20, 18);
  const widths = [260, 260, 190, 260, 220];
  let sy = 52;
  for (const w of widths) {
    await addRect(ctx, skel, w, 14, { fill: '#E2E8F0', r: 7, x: 20, y: sy });
    sy += 28;
  }
  // progress
  const prog = await addRect(ctx, c, 620, 84, { fill: '#FFFFFF', border: '#E2E8F0', r: 8, x: 16, y: 296 });
  await addText(ctx, prog, 'Uploading — contractor_invoices_oct.pdf', ctx.reg, 12, '#334155', 16, 12);
  await addRect(ctx, prog, 520, 6, { fill: '#EFF4FF', r: 3, x: 16, y: 34 });
  await addRect(ctx, prog, 312, 6, { fill: '#3B82F6', r: 3, x: 16, y: 34 });
  await addText(ctx, prog, '60%', ctx.mono, 11, '#64748B', 540, 28);
  await addText(ctx, prog, '✕', ctx.reg, 12, '#94A3B8', 590, 28);
  await addText(ctx, prog, 'resumable · Go agent retries on failure', ctx.reg, 11, '#94A3B8', 16, 56);
  return c;
}

// ── main ────────────────────────────────────────────────────────────────────
async function main() {
  const page = await getPage();
  // This page is dedicated plugin output — wipe it so re-runs are clean.
  for (const child of Array.from(page.children)) {
    child.remove();
  }

  const fonts = await loadFonts();
  const vars = await tryImportVariables();
  if (vars.ok) {
    figma.notify(`Imported "${COLLECTION_NAME}": ${vars.created} new variables (${vars.total} total).`, { timeout: 5000 });
  }

  const mkFrame = node('createFrame', 'createFrameAsync');
  const mkText = node('createText', 'createTextAsync');
  const mkComp = node('createComponent', 'createComponentAsync') || mkFrame;
  if (!mkFrame || !mkText) throw new Error('createFrame / createText unavailable in this build.');

  const holder = await mkFrame();
  holder.name = 'Haawks Design System';
  holder.fills = solid('#F8FAFC');
  holder.strokes = [];
  holder.cornerRadius = 8;
  holder.clipsContent = false;
  holder.resize(HOLDER_W, 800);
  page.appendChild(holder); // append BEFORE positioning
  holder.x = 40;
  holder.y = 40;

  const heading = await mkText();
  heading.fontName = fonts.med;
  heading.characters = 'Haawks Decloud · Sprint 01 Design System (complete)';
  heading.fills = solid('#0C2D6B');
  holder.appendChild(heading);
  heading.fontSize = 18;
  heading.x = PAD;
  heading.y = 20;

  const ctx = {
    mkFrame,
    mkText,
    mkComp,
    reg: fonts.reg,
    med: fonts.med,
    mono: fonts.mono,
    holder,
  };

  const builders = [
    [buildTokens, 560],
    [buildButtons, 230],
    [buildBadges, 120],
    [buildInputs, 330],
    [buildTable, 240],
    [buildModal, 280],
    [buildToasts, 230],
    [buildBanners, 190],
    [buildStates, 380],
  ];

  let y = 20 + 28 + GAP;
  for (const [build, h] of builders) {
    const s = await build(ctx);
    // cards were appended to holder in addCard; pin position, advance cursor
    s.x = PAD;
    s.y = y;
    y += h + GAP;
  }
  try {
    holder.resize(HOLDER_W, y + PAD - 24);
  } catch (e) {
    /* clipsContent is off; height is cosmetic */
  }

  figma.notify(
    vars.ok
      ? 'Complete: variables + full component library (deterministic layout).'
      : `Complete: full component library (deterministic). ${vars.why}.`,
    { timeout: 15000 },
  );
}

if (figma.editorType === 'figma') {
  main().catch((e) => {
    figma.notify(`Import failed: ${e && e.message ? e.message : e}`, { timeout: 15000 });
  });
} else {
  figma.notify('This plugin only runs in Figma Design files.', { timeout: 8000 });
}
