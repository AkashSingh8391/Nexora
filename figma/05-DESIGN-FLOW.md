# 05 · Complete Design Flow — how the system hangs together

One-page map: which surface, which components, which states, and which tokens each
screen uses. Design or review any screen in one hop.

## Surfaces → components → states

| Surface | Built from (03 library) | States (04) | Token bindings |
|---|---|---|---|
| **Login** | Card, Button/primary, Input(email+password), Alert | default · 400/409/429 error · OTP variant · rate-limit countdown | brand-600 CTA, danger alerts, mono OTP cells |
| **Verification pending** | Warning banner, OTP input (6 cells), Button/primary | pending · expired · wrong-code shake · 429 cooldown | warning tint, success toast on pass |
| **Shell — End User** | Sidebar (nav + badges), Breadcrumb, Cards | shell banners (PENDING/REJECTED/SUSPENDED) | brand-50 active pill, role badge tone = slate |
| **Shell — Firm Admin** | + role menu (Team/Billing/Audit/Settings), Audit Table | + session-expiry pill, activity dot | role badge = green, audit hashes in mono |
| **Files** (Sprint 3 preview) | Cards, Table, Empty state, Skeleton, Upload progress | empty · loading · upload-in-progress · conflict | success toasts, dashed empty well |
| **Audit & Evidence** | Audit Table (mono hash + status badges), Toast/error | row drawer, export progress | danger/sealed badge tones |
| **403 / 404 / 500** | Shell + centred state card, mono tag, Ghost/Primary buttons | 403 shows missing permission, 404 generic vs deleted-file, 500 correlation ID | muted palette, mono refs |
| **Client Exchange** | Magic-link banner, Checklist (progress bar), e-Sign modal, Payment-locked cards | link expiring · payment pending · signed | warning/info tones, lock icon |
| **System Admin console** | Dark top band, stat tiles, verification-queue Table, Confirm modal (type-guard) | pending/approved/rejected rows | dark navy band, status badges |

## The end-to-end flow (sequence)

```
[Email link / Login]
        │ 400/409/429 ──────────► [Login error state]
        ▼
[OTP verify]  (expired → resend · wrong → shake, 4 attempts → 429)
        ▼
[Shell]  ── PENDING ──► [warning banner, features locked, resend CTA]
        ── SUSPENDED ► [danger banner, sign-out only]
        ▼
[Feature screens]  gated menu items
        │ click gated ──► [403 + permission tag + Request access]
        │ dead link ────► [404 · deleted-file variant if audit:export]
        │ server 500 ───► [500 + correlation ID, retry disabled 10s]
        ▼
[Security events] ── every action lands in the Audit Table
                     └► toast (client) + audit row (server) + hash-chain seal
```

## Token binding rules (why screens stay consistent)

- **Every fill on every screen binds to a `haawks` variable** — never a raw hex.
  (If your build lacked the plugin variable API, use Tokens Studio on `01-DESIGN-SYSTEM/tokens.json`,
  then re-bind: select a fill → Variables tab → pick the matching variable.)
- **Semantic over brand**: status colours (`success/warning/danger/info`) never change per
  firm; only the `brand` block is overridable in firm themes.
- **Mono = trust**: anything a regulator copies or verifies (hashes, event IDs, correlation
  IDs, OTP digits, code numbers) uses JetBrains Mono.
- **Motion discipline**: 120ms hover/focus, 200ms modals/toasts/transitions; security
  surfaces (audit lists, hash display, signature states) never animate.

## Page map inside the Figma file

| Page | Contents |
|---|---|
| **Haawks Tokens & Components** (plugin output) | token reference card, Button/Badge sets, Inputs, Audit Table, Modal, Toasts, Banners, Empty/Loading/Progress/Tabs |
| **Design** | build the remaining components here (bind to variables) per `03-COMPONENT-LIBRARY.md` |
| **Shell** | `mockups/shell-*.svg` placed + final polished shell frames |
| **States** | `mockups/login-states.svg`, `verification-pending.svg`, `error-*.svg` |
| **Surfaces** | `mockups/client-exchange.svg`, `mockups/system-admin-console.svg` |
| **Flow** | this document, laid out as a Figma page + `flow-diagram.svg` |
