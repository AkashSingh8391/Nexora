# Haawks Decloud — Sprint 01 Design System · Client Brief

**One file, the whole system.** What was delivered, how it fits together, and where
to look at anything. Diagrams use [Mermaid](https://mermaid.js.org) (renders in GitHub,
Notion, VS Code) with ASCII fallbacks in the appendix.

---

## 1. What you're getting

Sprint 01 delivered the **Foundation + Application Shell** design system as a *single
living system in two mirrored halves*:

| Half | Where | What |
|---|---|---|
| **Figma** | page "Haawks Tokens & Components" + `figma/mockups/*.svg` | visual reference: token swatches, component cards (Button, Badge, Inputs, Audit Table, Modal, Toasts, Banners, Empty/Loading/Progress/Tabs), shell frames in 4 role/width variants, client + admin console surfaces, login/error state frames |
| **Code** | `clients/web` — `src/styles/tokens.css`, `src/components/ui/`, live route **/design-system** | the same system as working React components, bound to one token file, with an in-app gallery page used as the visual acceptance check |
| **Specs** | `figma/00…06` | direction, shell/navigation, component library, states & flows, end-to-end flow map, Figma ⇄ code governance |

**Quick look:** open the web app → log in → sidebar → **Design System**. One scroll shows
every component and every colour token, all read live from the token file — so what you
see there *is* what the app renders.

---

## 2. The system map — who sees which surface

Four roles, three surfaces. A Client never sees the firm shell; a System Admin never
sees a firm. This separation is by design (each surface has its own layout, auth, and
menu set).

```mermaid
flowchart LR
  subgraph FIRM["Firm shell (main app)"]
    EU["End User<br/>Files · Folders · Clients · Search"]
    FA["Firm Admin<br/>+ Team · Billing · Audit &amp; Evidence · Firm settings"]
  end
  subgraph CLIENT["Client Exchange (magic-link, no login form)"]
    CL["Client<br/>Matters · Document requests · E-sign · Own uploads"]
  end
  subgraph PLATFORM["Platform console (dark band, Haawks only)"]
    SA["System Admin<br/>Verification queue · Firms · Plans · Governance"]
  end
  EU -->|role menu hidden| FA
  FA -->|user:manage, firm:write, audit:export| AUDIT[("Audit events<br/>immutable, hash-chained")]
  SA -->|approve / reject| EU
  CL -.->|magic link, 24h expiry| EU

  style FIRM fill:#EFF4FF,stroke:#1A56DB
  style CLIENT fill:#E0F2FE,stroke:#0284C7
  style PLATFORM fill:#0C2D6B,color:#fff
```

| Role | Surface | Menu items | Gated by |
|---|---|---|---|
| End User | Firm shell | Files, Folders, Clients, Search | — |
| Firm Admin | Firm shell | + Team, Billing, Audit & Evidence, Firm settings | `user:manage` · `billing:read` · `audit:export` |
| Client | Client Exchange | My matters, Requests, Documents, Sign | matter scope, link expiry |
| System Admin | Platform console | Verification, Firms, Plans, Governance | platform role only |

---

## 3. End-to-end flow (the core journey)

From "email link" to "a sealed audit row" — the full sequence a firm admin traces.
Every step is a designed state (a Figma frame) and a code component.

```mermaid
sequenceDiagram
  participant U as User / Admin
  participant S as Haawks (shell + services)
  participant A as Audit log (hash-chain)

  U->>S: opens magic link or /login
  alt suspended account
    S-->>U: 409 banner "Account suspended"
  else too many attempts
    S-->>U: 429 countdown (0:30)
  end
  U->>S: email + password (or "use a code")
  S-->>U: OTP card — 6 mono cells, auto-advance
  U->>S: 6-digit code
  S->>A: event: auth.otp_verify · SEALED
  S-->>U: shell (nav filtered by role)
  alt account PENDING
    S-->>U: warning banner · features locked · Resend CTA
  end
  U->>S: opens gated menu item without permission
  S-->>U: 403 — names the missing permission (mono tag)
  U->>S: dead link to a deleted file
  S-->>U: 404 · "deleted (retention)" variant shows log link to audit:export holders
  S-->>U: server error → 500 + correlation id (Sentry handoff)
  U->>S: any action (upload, sign, suspend, export…)
  S->>A: event row + SHA-256 hash, chain-sealed
  A-->>U: toast (client) + audit row (admin)
```

**Key properties visible in the flow:**

- **Authn failures are states, not pages** — 400 / 409 / 429 render inline on the login
  card; 429 shows a live countdown and disables the button.
- **OTP cells are monospaced**, auto-advance, 5 attempts, then rate-limited (429).
- **403 never leaks** — it names the permission you *lack*, never the resources you
  can see.
- **Every action lands in the audit log** as a hash-chained row (`SEALED` status), and
  the admin sees both the toast and the row. This is the product's trust promise.

---

## 4. Component inventory (what the system contains)

One table, the whole library. Each row is a component in `clients/web/src/components/ui/`
and a card on the Figma page.

| Component | Variants / states | Used in |
|---|---|---|
| **Button** | 5 variants (primary · secondary · ghost · danger · success) × 3 sizes (sm/md/lg) · loading · disabled | every CTA; one primary per screen |
| **Badge** | 6 tones · `mono` mode · role mapping helper | roles, statuses, file types |
| **Card / Well** | elevated · header + actions | content blocks |
| **Inputs** | Input (default/focus/error/disabled) · Select · OTP (6 mono cells) · Checkbox/Radio · Toggle · Password (strength bars + show/hide) | login, firm setup, OTP verify, settings |
| **Modal / Confirm** | sm/lg · backdrop 40% · Escape + focus-trap · **type-guard** ("type CONFIRM") | firm details, destructive confirmations |
| **Toast** | info · success · **error = sticky + retry** · max 3, top-right | all app events |
| **Banner** | warning · danger · info · success | account status (PENDING / SUSPENDED / read-only) |
| **AuditTable** | header + rows · mono hash ⧉ copy-on-click · row → JSON drawer · status badges | Audit & Evidence (admin) |
| **Skeleton / Spinner / UploadProgress** | shimmer rows · determinate 60% bar, cancel ×, "resumable · Go agent" | files, uploads, session refresh |
| **Tabs / EmptyState / ErrorPage** | 403 (permission tag) · 404 (deleted-file variant) · 500 (correlation ref) | navigation + error handling |

---

## 5. Design rules that keep it consistent

Short list — these are the decisions a reviewer should check every new screen against:

1. **No raw hex in components.** Every fill/spacing/type value comes from one token
   file (`tokens.css` ⇄ `tokens.json`). Change one, everything moves.
2. **Semantic status colours never drift per firm.** Only the `brand` block is
   per-firm; success/warning/danger/info and neutrals are fixed.
3. **Mono = trust.** Anything a regulator copies or verifies — hashes, event ids,
   correlation refs, OTP digits, company numbers — is monospaced.
4. **One primary CTA per screen**; destructive actions get the type-guard modal.
5. **Motion discipline** — 120 ms hover / 200 ms modals-toasts; security surfaces
   (audit, hash display, signature state) never animate; all motion off under
   `prefers-reduced-motion`.
6. **States are banners over the shell, not separate pages** — a suspended user still
   sees the shell so the reason is legible.

---

## 6. Change process (who touches what)

```
token change    tokens.json  →  tokens.css  →  Figma variables + Tailwind  →  /design-system QA
component change Figma (Design page)  →  clients/web/src/components/ui/  →  gallery instance added
```

The gallery route (`/design-system`) is the acceptance test: if a colour, variant or
state is wrong anywhere, it is wrong there first.

---

## Appendix A — ASCII fallbacks (no Mermaid renderer needed)

**Surface map:**

```
┌─ Firm shell ────────────────┐   ┌─ Client Exchange ────┐   ┌─ Platform console ───┐
│ End User: Files Folders     │   │ magic link · 24h     │   │ dark band · Haawks  │
│ Clients Search              │   │ matters · requests   │   │ verification queue  │
│ Firm Admin: + Team Billing  │   │ e-sign · uploads     │   │ firms · plans ·     │
│ Audit & Evidence Settings   │   │ payment locks        │   │ governance          │
└─────────────────────────────┘   └───────────────────────┘   └─────────────────────┘
        │   role-gated menus               no login form           cross-firm only
        ▼
   every action → audit event (SHA-256, chain-sealed, SEALED)
```

**Journey (condensed):**

```
link/login ─┬─ 400 bad creds ─ retry
            ├─ 409 suspended ─ contact admin
            └─ 429 cooldown ─ timer
   │
   ▼
OTP (6 mono cells, 5 tries) ─ expired → resend w/ cooldown
   │
   ▼
Shell ─ PENDING banner (features locked) ─ REJECTED banner (re-submit)
   │
   ├── gated menu → 403 (missing-permission tag, Request access)
   ├── dead link   → 404 (generic / deleted-file variant)
   └── 500         → correlation id + support link
   │
   ▼
every action → toast (client) + audit row (admin) + hash-chain seal
```

**Error matrix:**

```
code   shown on                        action offered
400    login inline alert              retry
403    missing permission (mono tag)   Request access → firm admin ticket
404    page or deleted file            back to files / open search
409    suspended (login + banner)      contact firm admin / sign out
429    cooldown (login / OTP)          live countdown, button disabled
500    correlation id (mono)          Try again (10s lockout) / support
```

---

*Companion docs in `figma/`: 00 index · 01 design system · 02 shell & navigation ·
03 component library · 04 states & flows · 05 design flow · 06 system parity &
governance. This brief is self-contained; the others are depth for the team.*
