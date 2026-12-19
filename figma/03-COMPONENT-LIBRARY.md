# 03 · Common Components Library

All components: `radius-md` unless noted, `shadow-sm` default, 4pt spacing grid, focus ring = 2px `brand-500` offset (keyboard-visible on every interactive element). Heights: sm 32 / md 36 / lg 44.

## 1. Button

| Variant | Fill | Text | Use |
|---|---|---|---|
| **Primary** | `brand-600` → hover `brand-500` | `#FFFFFF` | One primary CTA per view (Save, Create, Sign in) |
| **Secondary** | white + 1px `slate-200` border → hover `slate-50` | `slate-700` | Non-primary actions |
| **Ghost** | transparent → hover `slate-100` | `slate-600` | Low-emphasis, icon+label |
| **Danger** | `#DC2626` → hover `#B91C1C` | `#FFFFFF` | Delete, suspend, revoke |
| **Success** | `#16A34A` → hover `#15803D` | `#FFFFFF` | Rare: complete verification |

States: default / hover / active (fill −10% luminance) / **disabled** (`slate-100` fill, `slate-400` text, no pointer) / **loading** (spinner replaces label, width fixed to prevent shift). Sizes sm/md/lg; icon-left slot. Rule: exactly one Primary per screen.

## 2. Form

- **Label** `xs`/`sm` `slate-600`, 4px above control; `*` for required in `slate-400`.
- **Input** 36px, `radius-md`, 1px `slate-200`; placeholder `slate-400`; focus: border `brand-500` + ring.
- **Error input**: border `danger`, message `xs` `danger` with warning-icon, no green "success" state unless verification is critical (e.g. OTP).
- Fields: text, email, password (with show/hide + strength meter: 3 bars, red/amber/green), select (caret), checkbox (16px, `brand-600` check), radio (16px), toggle (36×20, `brand-600` on).
- **OTP input**: six 44×48 cells, mono digits, auto-advance, resend link disabled with countdown `xs slate-500` ("Resend in 0:42").
- Validation timing: on blur; re-validate on submit; never block typing.

## 3. Table

- Density: comfortable (40px rows) / compact (32px) — toggle per view.
- Header: `xs` uppercase `slate-500`, sticky, sortable (▲▼ `slate-400`).
- Cells: `sm`; **hash/ID cells: mono `sm`**, truncated with copy-on-click + toast confirmation.
- Row hover `slate-50`; selected `brand-50` with 3px `brand-500` left rule; empty row area → Empty state.
- **Audit events table** (Sprint-2 schema mapping): columns `time (sm) / actor (sm) / action (Badge) / resource (sm) / hash (mono, truncated) / status (Badge)`. Row click → drawer with full JSON `details` in a mono pre-block.

## 4. Modal & Drawer

- **Modal**: 480px (sm) / 640px (lg), `radius-lg`, `shadow-lg`, backdrop `slate-900 @ 40%`; header `title-md` + close (X ghost); footer right-aligned: Secondary then Primary; Escape + focus-trap; destructive variants add a "type CONFIRM" guard field.
- **Drawer** (right, 480px): file detail, audit event detail, session list; `shadow-lg`, 200ms slide.
- **Confirm dialog**: 360px, icon `warning`, title + one-line body + Cancel/Delete.

## 5. Toast / Notification

- Top-right stack, 320px, `radius-lg` `shadow-lg`: 40ms in / 200ms out, 5s auto-dismiss, pause on hover, up to 3 visible.
- Kinds: `info` (left border `info`), `success` (`success`), `error` (`danger`, no auto-dismiss, Retry link).
- Icon + `sm` title + `xs` detail + optional action link; dismiss X ghost.
- **Security events** (login from new device, OTP sent, role changed) arrive as toasts AND an audit event.

## 6. Badge / Chip / Tag

- `full` radius, `xs` 500: role (Firm Admin `success` tint, End User `slate`, Client `info` tint, System Admin `brand` tint, READ_ONLY `warning` tint), status (Active/PENDING/SUSPENDED → success/warning/danger), file type (PDF/DOCX/XLSX mono tag), retention class chip.
- Removable chips add × (hover `slate-200`).

## 7. Empty States

- Illustration-free: 48px icon circle `slate-100` + `title-md` + one `sm` line + one action. Variants: **No files** (Upload button), **No results** (Clear filters ghost), **No audit events** (info: "Events appear here as your firm uses Nexora"), **No sessions**.

## 8. Loading States

- **Skeleton**: `slate-100` blocks with 120ms shimmer; layout mirrors final content (list = 3 rows, table = 5 rows + 4 cols, cards = 2×2).
- **Spinners**: 16px (inline, next to label), 24px (centred on modal load). Never block the shell.
- **Progress** (uploads): determinate bar `brand-500` on `brand-50` track, mono % label, per-file rows with cancel X.

## 9. Error States (inline)

- `danger` left-border 3px, `slate-50` bg, `sm` title + `xs` detail + Retry ghost. Uses: network fail on a card, file version conflict (with **Compare / Keep both** actions per PRD sync model).

## 10. Status Page Fragments (shared)

- `Verification pending` banner (top of content, `warning` tint, "Finish verification" link)
- `Read-only mode` banner (`warning`, no action — role constraint)
- `Session expiring` countdown pill in sidebar footer (mono, `danger` < 60s)
