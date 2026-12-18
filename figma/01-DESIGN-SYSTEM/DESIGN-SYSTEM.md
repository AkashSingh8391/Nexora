# 01 · Design System — Direction & Foundations

## Principles

1. **Calm, professional, evidence-grade.** This is UK accountancy software — the visual register is the same as a good tax dashboard, not a consumer app. Restrained colour, dense but breathable layout, no decoration without function.
2. **Trust is the product.** Anything that touches an audit event, a hash chain, or a signature must *look* trustworthy: monospace for hashes, visible verification states, never decorative motion on security surfaces.
3. **Token-driven.** Every colour, space and type decision resolves to a token in `tokens.json` / `tokens.css`. A frame with a hardcoded hex is a bug.
4. **Per-firm branding is a token override, not a redesign.** A firm's theme swaps the `brand` block only. `success/warning/danger/info`, neutrals, and type are fixed — semantics must not drift between firms.
5. **Accessibility is a build requirement, not a pass.** All text/background pairs ≥ 4.5:1 (body) and 3:1 (large/labels). Focus rings are brand-500 at 2px, always visible.

## Colour

| Token | Value | Use |
|---|---|---|
| `brand-50/100` | `#EFF4FF / #DBE7FF` | Tinted fills: selected nav, info banners, hover tints |
| `brand-500` | `#3B82F6` | Focus rings, icons, links, active states |
| `brand-600` | `#1A56DB` | **Primary button fill**, hover `brand-500` |
| `brand-900` | `#0C2D6B` | Headings on white, sidebar wordmark, dark-on-light |
| `slate-50` | `#F8FAFC` | Page canvas |
| `slate-100/200` | `#F1F5F9 / #E2E8F0` | Inset wells, borders |
| `slate-400/500/600` | `#94A3B8 / #64748B / #475569` | Muted → secondary text, placeholders |
| `slate-900` | `#0F172A` | Primary text |
| `success` | `#16A34A` | Granted permission, verified, healthy session |
| `warning` | `#D97706` | Pending verification, read-only role, degraded mode |
| `danger` | `#DC2626` | Errors, destructive, suspended account |
| `info` | `#0284C7` | OTP codes, hints, non-blocking notices |

Contrast notes (verify in Figma, WCAG 2.1 AA): `slate-900 on slate-50` ≈ 15.9:1; `slate-600 on white` ≈ 6.5:1; `brand-600 on white` ≈ 5.6:1 (body ok); **white on `brand-500` is only ~3.5:1 — use `brand-600` for filled buttons, `brand-500` for icons/links only.**

## Typography

Inter. One family, three weights (400 / 500 / 600). No italics in the product UI.

| Style | Size / LH | Weight | Where |
|---|---|---|---|
| `xs` | 12 / 16 | 400 | Captions, table headers, badges, timestamps |
| `sm` | 14 / 20 | 400 | Body default, table cells, form labels |
| `base` | 16 / 24 | 400 | Primary reading text, empty-state copy |
| `title-md` | 18 / 28 | 600 | Card titles, section heads |
| `title-lg` | 20 / 28 | 600 | Page titles in content |
| `heading-2xl` | 24 / 32 | 600 | Login/403/404/500 titles |
| `mono` | 14 / 20 | 400 | **Hashes, event IDs, Merkle roots, correlation IDs** — always JetBrains Mono |

Rules: max 3 type sizes on a screen; 600-weight only for heads/CTAs; monospace reserved for anything a regulator might copy or verify.

## Spacing & layout

4pt grid. `space-1…16` = 4/8/12/16/20/24/32/40/48/64.

- **Shell** (≥ `lg` 1024px): 240px sidebar + flexible content, content capped at 896px, 24px page padding.
- **Shell** (`md` 768–1023px): sidebar collapses to a 64px icon rail; labels truncate.
- **Shell** (< `md` 768px, tablet): rail folds into a top bar + drawer.
- Component internal padding: controls `space-3` (12) vertical / `space-4` (16) horizontal; cards `space-6` (24); modals `space-6`–`space-8`.
- Vertical rhythm between sections: `space-6` (24); between card grids: `space-4` (16).

## Radii & elevation

`sm 4 / md 6 / lg 8 / full`. Buttons & inputs `md`; cards & toasts `lg`; modals `lg`; badges `full`.
Elevation: `sm` (list items), `md` (elevated cards), `lg` (modals, toasts, drawers). No `lg` on persistent chrome — the shell is flat `shadow-sm`.

## Motion

- `fast` 120ms — hover, focus, tooltip.
- `base` 200ms — modal open/close, toast in/out, page transition, drawer.
- Easing standard `cubic-bezier(0.4,0,0.2,1)`.
- **Never animate security surfaces** (audit lists, hash display, signature state). Motion budget: subtle, non-distracting; respect `prefers-reduced-motion` → disable.

## Iconography

- 16px and 20px icons, 1.5px stroke, currentColor.
- Set: navigation (files, folders, clients, search, settings, team, billing, audit, logout), status (check, warning triangle, info, lock, shield, clock), actions (upload, share, download, more).
- Selected nav icon: `brand-600` fill-stroke on `brand-50` pill.
- Icons are never the sole carrier of meaning — pair with a text label in nav.
