# Sprint 01 — Foundation + Application Shell · Figma Deliverable Set

This folder is the **complete Sprint 01 Figma scope**: design-system direction · application
shell · navigation · common components · common states. Everything the sprint's Figma line
asks for, made concrete and buildable.

```
figma/
├── 00-INDEX.md                          ← you are here
├── 01-DESIGN-SYSTEM/
│   ├── DESIGN-SYSTEM.md                ← direction: principles, colour/typography/spacing/motion rules
│   ├── tokens.css                      ← CSS custom properties (source of truth, mirrored in the web client)
│   ├── tokens.json                     ← W3C design tokens — import as Figma variables via Tokens Studio
│   └── figma-import.js                 ← plugin script: variable collection (if API available) + token card + full component library (Button, Badge, Inputs, Audit Table, Modal, Toasts, Banners, Empty/Loading/Progress/Tabs)
├── 02-SHELL-AND-NAVIGATION.md          ← shell anatomy, role-based menu visibility matrix, responsive, breadcrumbs
├── 03-COMPONENT-LIBRARY.md            ← buttons, forms, tables, modals, toasts, badges, empty/loading/error
├── 04-STATES-AND-FLOWS.md             ← login/OTP/account states, 403/404/500, role matrix, flow map
├── 05-DESIGN-FLOW.md                        ← surface → component → state → token map, end-to-end flow
├── 06-SYSTEM-PARITY.md                      ← Figma ⇄ code parity map, governance, change process
└── mockups/                            ← import-ready SVG reference frames
    ├── shell-end-user.svg             ← shell, End User (no role menu)
    ├── shell-firm-admin.svg           ← shell, Firm Admin (Team/Billing/Audit/Settings + audit table)
    ├── shell-rail-md.svg              ← md breakpoint: 64px icon rail
    ├── shell-drawer-mobile.svg        ← < md: top bar + slide-over drawer
    ├── client-exchange.svg            ← Client surface (magic link, checklist, e-sign, payment lock)
    ├── system-admin-console.svg       ← Haawks platform surface (verification queue, governance)
    ├── login-states.svg               ← login default / 400-409-429 errors / OTP
    ├── verification-pending.svg       ← PENDING banner + OTP card + sub-states
    ├── error-403-access-denied.svg    ← shell intact, missing-permission tag, Request access
    ├── error-404-not-found.svg        ← generic + deleted-file (retention) variants
    ├── error-500-server.svg           ← correlation ID (Sentry handoff), no retry storm
    └── component-gallery.svg          ← all component states in one reference sheet
```

## Conventions

- Pages are numbered `01…`; **Design** page holds the component library, **Shell** page holds app
  frames, **States** page holds error/login/account frames.
- **No hardcoded values in frames** — bind fills/type/spacing to the variables in `tokens.json`
  (1:1 name mapping: `color/brand/500` → *Color/Brand/500*). `tokens.css` uses the same names
  as CSS custom properties.
- Error states in this set mirror the **real backend**: 400/409/429/500 map 1:1 to
  `GlobalExceptionHandler` in identity-service and `RBACInterceptor` in core-app.

## Getting this into Figma (pick one)

1. **Import-ready mockups** — drag the SVGs in as reference frames (*Place image*), then build
   the component set from `03-COMPONENT-LIBRARY.md`, binding fills/type/spacing to the tokens.
2. **Plugin** (fastest) — *Plugins → Development → New plugin* "Run once", paste
   `01-DESIGN-SYSTEM/figma-import.js` into `code.js`, set `documentAccess` to `full-document`
   in `manifest.json`, run. It creates a "Haawks Design System" page with 9 stacked cards:
   token reference, Button/Badge (manual grid — right-click → *Create component set*), inputs,
   audit table, modal, toasts, banners, empty/loading/progress/tabs. The layout is
   deterministic on purpose (this build's API quirks are documented in the file header).
3. **Tokens Studio** — import `tokens.json` as a variables set; colours, spacing, radii,
   type styles appear as Figma variables automatically.

## Link to code — the complete system

| Design system piece | Code (clients/web) |
|---|---|
| `tokens.json` (Figma truth) | `src/styles/tokens.css` (code truth, 1:1 names) → `tailwind.config.js` (bound) |
| `03-COMPONENT-LIBRARY.md` | `src/components/ui/` package — `Button, Badge, Card, Inputs (Input/Select/OtpInput/Toggle/PasswordInput), Modal+ConfirmModal, Toast, Banner, Display (Skeleton/Spinner/UploadProgress/Tabs/EmptyState/ErrorPage), AuditTable, Common (Alert/SectionTitle)` |
| `04-STATES-AND-FLOWS.md` | error/account states live in `Shell` banners + `ErrorPage` |
| Visual QA of all of the above | **`/design-system` route** (`src/features/design-system/DesignSystemPage.tsx`, in the shell nav) — renders every component + live token swatches |
| Governance / change process | `06-SYSTEM-PARITY.md` — tokens change in one place, components change in Figma then code, gallery = acceptance test |

## Role model (used across shell · navigation · states)

| Role | Surface | Notes |
|---|---|---|
| End User (Staff) | Main app shell | file/client/search menus only |
| Firm Admin | Main app shell | + team / billing / governance / firm-settings menus |
| Client (external) | **Client Exchange** surface | magic link, never the main shell |
| System Admin (Haawks) | **Platform console** surface | verification / governance / firm lifecycle |

## Sprint 01 checklist coverage

| Sprint 01 deliverable | Where |
|---|---|
| Design system direction | `01-DESIGN-SYSTEM/DESIGN-SYSTEM.md` (principles + token specs) |
| Application shell | `02-SHELL-AND-NAVIGATION.md` + 4 shell mockups |
| Navigation (role-based, responsive, breadcrumbs) | `02-…` menu matrix + rail/drawer mockups |
| Common components | `03-COMPONENT-LIBRARY.md` + `mockups/component-gallery.svg` |
| Common states (empty/loading/error) | `03` §7-§9 + gallery; error pages `error-403/404/500` |
