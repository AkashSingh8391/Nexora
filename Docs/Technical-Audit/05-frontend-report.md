# Web application

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

**Build status.** All five auth store tests passed. The production bundle failed at `clients/web/src/features/auth/LoginPage.tsx:9` because Vite could not resolve `./LoginPage.css`. An interactive browser journey was not verified.

| Surface | Source evidence | Coverage |
|---|---|---|
| Landing, login and registration | Public routes in App.tsx | Login redirects an authenticated user to the dashboard. Visual rendering and sign-in completion remain unverified. |
| Dashboard | Authenticated route. DashboardPage queries team and audit data. | Queries found in source. Live responses and role-specific rendering remain unverified. |
| Team, settings and audit | Team and audit require user management permission. Settings requires firm write permission. | Settings reads the active user and displays permission indicators. Client-side guards require corresponding server checks. |
| Files | FilesPage displays an empty state and a permission-dependent message. | No file listing request or upload interaction in this component. |
| Account and error states | Shell renders pending and suspended banners. Protected routes include an in-shell missing-page view. | Browser navigation, refresh and recovery remain to be exercised. |

**Test coverage.** `store.test.ts` checks wildcard, explicit and empty permissions, plus successful and failed code sign-in at the store level. It does not mount the login page, which explains how the tests could pass despite the missing stylesheet.

**Local integration.** The Vite proxy sends authentication traffic to identity (default 8081) and other API traffic to core (default 8080). Both ports are configurable. Browser acceptance should use the fixed build and a known test firm.
