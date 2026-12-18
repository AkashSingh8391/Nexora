# 04 · Common States & Flows

Account states below map 1:1 to the implemented backend (identity-service `User.status` + `GlobalExceptionHandler` error codes), so the screens a designer ships are the screens the API can actually produce.

## Account status states (main shell, top-of-content banners)

| State | Trigger (`User.status`) | Banner / rule | What is locked |
|---|---|---|---|
| **Verified** | `ACTIVE` | none | — |
| **Verification pending** | `PENDING` | `warning` banner "Your account is pending verification" + CTA *Resend code* (info tone) | Client-document & e-sign features locked; read-only Smart Drive; badge `PENDING` on user footer |
| **Rejected** | `REJECTED` | `danger` banner with reason + *Re-submit* Secondary + *Contact admin* ghost | All features read-only; no invite rights |
| **Suspended** | `SUSPENDED` | `danger` banner "Account suspended — contact your firm admin"; sign-out only | Everything; sessions revoked server-side (login returns 409 `CONFLICT`) |

States are *banners over the shell*, not separate pages — a suspended user still sees the shell so the reason is legible.

## Login & verification (Sprint 2 scope, design here)

| Frame | Key elements | States shown |
|---|---|---|
| **Login — default** | centered card (448px) on `brand-50` canvas; email + password; *Sign in* Primary; OTP alt link "Use a code instead" | empty / validating (Primary loading) |
| **Login — error** | `danger` inline alert above form: "Invalid credentials" / "Account suspended" (409) / "Too many attempts — try again in 30s" (429, resend countdown) | 400 / 409 / 429 |
| **Login — OTP** | phone + 6-cell OTP input (mono, auto-advance), resend countdown, *Verify* Primary; wrong code → cell shake + `danger` message, 5 attempts then 429 | sending / verifying / expired / consumed |
| **Verification pending** | post-register page: "We sent a code to +44 7••• ••0123" + OTP cells + reschedule/retry; success → auto-forward to shell + `success` toast | pending / success / expired |
| **Account created (first run)** | firm setup wizard: firm name, company number, admin email, password + strength; completion screen = 201 response copy | step 1/2, error (firm exists → 400 inline) |

## Error pages (shell intact, content swapped)

| Page | Code | Title | Body / actions |
|---|---|---|---|
| **Access denied** | 403 / `FORBIDDEN` | "You don't have access to this" | shows missing permission (mono tag, e.g. `user:manage`) + role Badge + *Request access* (Primary, opens ticket-style form to firm admin) + *Back to files* ghost. **Never** lists what they *can* see — that's an info leak. |
| **Not found** | 404 | "This page doesn't exist" | *Back to files* Primary + *Open search* ghost; if it's a dead deep link to a **deleted file** (retention), add "Deleted — see deletion log" link to admin when `audit:export` held. |
| **Server error** | 500 | "Something went wrong" | correlation ID shown in `mono xs` (Sentry-ready, supports support handoff) + *Try again* ghost + *Contact support* link. No retry storm: disable button 10s after click. |

## Role-based states (cross-role matrix)

| Feature | End User | Firm Admin | Client | System Admin |
|---|---|---|---|---|
| See own files | ✓ | ✓ | own matters only (magic link scope) | — (console surface) |
| Team / invite | — | ✓ (`user:manage`) | — | — |
| Billing / plan | — | ✓ (`billing:read`) | — | plans + firm lifecycle |
| Audit & evidence export | — | ✓ (`audit:export`) | — | cross-firm governance |
| E-sign | ✓ (own docs) | ✓ | ✓ (their docs) | — |
| Suspension view | banner only | can suspend (409 state designer owns) | sees 401 + "contact your firm" | suspension + firm lifecycle |

## Client Exchange (separate surface — NOT the main shell)

- Entry: magic link (email) → **no login form**; session auto-created, expiry banner ("Link expires in 24h").
- Surfaces: my matters, document requests (checklist progress bar `sm`), e-sign (`signature pad` modal with `Confirm` type-guard), upload own documents, payment-locked deliverables (locked cards, unlock via Stripe — `warning` "Not yet available — payment pending").
- No navigation to firm internals; every link is scoped to the client's `ClientParty` + matter.

## Flow map (author as a Figma flow / storyboards page)

```
[Email link / Login]
   │ invalid ──► [Login error 400/429] ──(retry)──► [Login]
   │ suspended ─► [409 banner] ──(admin contact)──► [Support]
   ▼
[OTP verify] ──(expired)──► [Resend, cooldown]
   ▼
[Shell] ──(status PENDING)──► [Pending banner + resend]
   │                          ─► [Rejected banner + re-submit]
   │
   ├── click gated menu ─► [403 Access denied (permission tag)]
   ├── dead link ────────► [404 / deleted-file variant]
   └── 500 ───────────────► [500 + correlation id]
```

Frames list (author each once, state variants as component states, not separate frames):
`Login-default`, `Login-error-400`, `Login-error-409`, `Login-429-countdown`, `Login-OTP`, `Verification-pending`, `Access-denied-403`, `Not-found-404`, `Server-error-500`, `Shell-banners (PENDING / REJECTED / SUSPENDED / read-only / session-expiry)` → SVGs for the core ones are in `../mockups/`.
