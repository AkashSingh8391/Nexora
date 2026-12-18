# 02 · Application Shell & Navigation

## Shell layout (main app surface — End User & Firm Admin)

```
┌──────────────────────────────────────────────────────────────────────┐
│  SIDEBAR (240px)                    CONTENT (flex, max 896px)       │
│ ┌──────────────┐                  ┌──────────────────────────────┐  │
│ │ ◆ Haawks     │                  │  Breadcrumb:  Files / All    │  │
│ │   Decloud    │                  │  ──────────────────────────  │  │
│ │  Smart Drive │                  │  Page title (title-lg)      │  │
│ ├──────────────┤                  │  Sub-hint (sm, slate-500)    │  │
│ │ NAV GROUP    │                  │  ──────────────────────────  │  │
│ │  Files       │  ← selected      │                              │  │
│ │  Folders     │   brand-50 pill  │  PAGE BODY                    │  │
│ │  Clients     │                  │  (cards / tables / forms)    │  │
│ │  Search      │                  │  width 896, pad 24           │  │
│ │ ──────────── │                  │                              │  │
│ │ NAV GROUP    │                  │                              │  │
│ │  (role)      │                  │                              │  │
│ ├──────────────┤                  │                              │  │
│ │ user + badge │                  │                              │  │
│ │ Sign out     │                  │                              │  │
│ └──────────────┘                  └──────────────────────────────┘  │
└──────────────────────────────────────────────────────────────────────┘
```

Sidebar sections: **Wordmark** (`◆ Haawks Decloud` + `Smart Drive` sub, brand-900), **Core nav** (always visible to both app roles), **Role nav** (filtered), **User footer** (name + role Badge + Sign out).

## Role-based menu visibility

Menu items are **permission-gated**, not just role-gated (the server owns truth; the UI hides what it will 403). This matches the live `RBACService` matrix in `services/core-app`.

| Item | End User | Firm Admin | Gating rule |
|---|---|---|---|
| Files | ✓ | ✓ | always |
| Folders | ✓ | ✓ | always |
| Clients | ✓ | ✓ | always |
| Search | ✓ | ✓ | always |
| Team | — | ✓ | `user:manage` |
| Billing | — | ✓ | `billing:read` |
| Audit & Evidence | — | ✓ | `audit:export` |
| Settings (firm) | — | ✓ | `firm:write` |
| Settings (own profile) | ✓ | ✓ | self |

- **Client (external)** does NOT get this shell — they land in the **Client Exchange** surface (magic link, read + comment + e-sign + upload own docs). See `04-STATES-AND-FLOWS.md` §Client Exchange.
- **System Admin (Haawks)** uses a separate **platform console** surface (verification queue, governance, plans, firm lifecycle) — distinct brand, not this shell.
- When a role lacks permission for an item that could be *deep-linked* (e.g. a share link to Team), the route renders the **403 / Access Denied** state, it is not silently hidden there — hiding hides the *menu*; the route still guards.

## Responsive behaviour

| Range | Sidebar |
|---|---|
| ≥ `lg` (1024) | Full 240px, labels + icons |
| `md`–`lg` (768–1023) | **Icon rail 64px**, labels truncated to tooltips; role items that need a label get a badge dot |
| < `md` (< 768, tablet) | Rail → **top bar (wordmark + hamburger + user) + drawer** (left slide-over, `shadow-lg`); drawer is focus-trapped, Escape closes |

## Breadcrumbs

- Pattern: `{FirmName} / {Section} / {Page}`. Firm name from session context (one user = exactly one firm).
- Style: `xs`, `slate-500` for ancestors, `slate-700` for current, `›` separators in `slate-400`, current is **not** a link.
- On deep pages (e.g. file detail) collapse older ancestors to an ellipsis button showing last 2.

## Navigation feedback & state

- **Active item**: `brand-50` rounded pill, `brand-600` icon, `brand-900` label, medium weight.
- **Hover** (inactive): `slate-100` fill, 120ms.
- **Section divider**: 1px `slate-200`, labels `xs` uppercase `slate-400` 8px letter-spacing.
- **Unread / activity dot**: 6px `brand-500` on the right of a nav item (e.g. new client document request). A11y: paired with an aria-label, not colour alone.
- **Loading a nav target**: content area shows a skeleton (see `03-COMPONENT-LIBRARY` §Loading), sidebar stays; no full-shell spinners.

## Page transitions

- Content swaps: fade+slide 4px, 200ms standard easing; sidebar is static (never transitions).
- Reduced-motion: instant swap.

## Shell component inventory (build as a component set)

- `Shell` (frame composition: sidebar + content + breadcrumb)
- `Sidebar` (wordmark, nav group, user footer) — variants: full / rail / drawer
- `NavGroup` (label + items)
- `NavItem` — states: default / hover / active / disabled / with-activity-dot; variant: icon+label / icon-only
- `UserFooter` (avatar-or-initials, name, role Badge, sign out)

Frames to author: **Shell — End User**, **Shell — Firm Admin** (extra role group), **Shell — Rail (md)**, **Shell — Drawer (mobile)**, **Breadcrumb**, and the **404 / 403 / 500** empty-shell states (content only, shell intact).
