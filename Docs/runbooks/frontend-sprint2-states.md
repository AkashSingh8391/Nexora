# Sprint 2 — Frontend states (account/error + audit)

Reference for the two Sprint-2 frontend deliverables and where they live.
All paths relative to `clients/web/`.

## 1. Account / error states

**In-shell banners** — `src/components/Shell.tsx`
- `user.status === 'PENDING'` → dismissible warning Banner ("Verify your email…").
- `user.status === 'SUSPENDED'` → danger Banner (contact firm admin).
- Rendered inside the shell (a suspended user still sees the layout so the
  reason stays legible). Driven by `UserInfo.status` (`src/features/auth/types.ts`).

**Login error mapping** — `src/features/auth/LoginPage.tsx` (`errorState`)
- `400` / default → "Sign-in failed" (invalid credentials / unknown user).
- `409` / `CONFLICT` → "Account unavailable" (suspended or no active role).
- `429` / `RATE_LIMITED` → "Too many attempts" with a live 30s cooldown that
  locks the submit button (`Wait Ns` label) until the timer elapses.
- Status/`code` come from `AuthError` produced in `src/features/auth/api.ts`
  (`toAuthError`), which surfaces the axios response status + `body.error`.

**403 access-denied** — `src/components/guards.tsx` (`RequirePermission` →
`AccessDenied`): shown instead of a redirect when the user lacks the permission.

**404** — `src/features/errors/NotFound.tsx` (in-shell, caught by `Route
path="*"` under the guarded Shell) via `src/App.tsx`.

**500 whole-app** — `src/features/errors/ErrorBoundary.tsx` (class boundary in
`src/main.tsx`), re-mounts the tree on "Try again" or signs out on "Sign out".

## 2. Admin Audit page

`src/features/audit/AuditPage.tsx`, routed at `/audit` behind `user:manage`
(`src/App.tsx`), nav item in `Shell.tsx`.

- Lists the firm's audit events newest-first (client-side sort in `AuditPage`).
- Live chain-verification status: "Verify chain" fires
  `GET /api/v1/audit/verify`; success shows a green Banner, a break shows a red
  Banner at `brokenAtSeq`.
- Both endpoints go through the Bearer-token client `src/lib/api/audit.ts`
  (`auditApi.events` / `auditApi.verify`).
- Table + hash copy-on-click: `src/components/ui/AuditTable.tsx`.

**Note:** the UI codes defensively over the backend shape (optional `resourceId`,
`eventHash`, etc.); a missing field degrades to "LOGGED"/empty rather than
crashing. The core-app endpoints (`/api/v1/audit/events`, `/verify`) are live —
"Verify chain" returns the chain status banner (intact / broken-at-#N).
