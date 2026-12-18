# Sprint 2 acceptance review

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

**Decision on 19 November 2026: hold closeout.** The delivery plan defines Sprint 2 as account, authentication, roles and access (days 6–10). The following assessment maps the eight plan items to current engineering evidence.

| Plan item | Evidence available | Remaining acceptance check |
|---|---|---|
| Sign in / account access | Identity and auth store tests passed. | Restore the production build and complete sign-in in a browser. |
| Verification / session handling | Code-verification, refresh, logout and revocation operations exist. | Demonstrate expiry, renewal and post-revocation behaviour against live services. |
| User and firm relationship | Firm and team services exist. Client-file creation uses a generated firm ID. | Verify membership and correct persisted ownership across firms. |
| Role identification | Team roles API, permission store and settings role display exist. | Confirm admin and staff identities and permissions using test accounts. |
| Server-side authorisation / RBAC | Core permission unit tests passed. The review found gaps in trusted context and client-file enforcement. | Close A02 and A03 in the issue register. |
| Role-based navigation | Team, audit and settings routes have permission guards. | Exercise permitted and denied navigation for both roles. |
| Account / error states | Pending and suspended banners, route guards and missing-page handling exist in source. | Observe actual pending, denied and suspended journeys, including server-side enforcement. |
| Required security / audit events | Core and identity include audit writers. Shared chain code and migrations exist. | Reconcile events across both services, including denial and failure cases, then verify chain and visibility. |

**Acceptance evidence to retain.** Record the tested revision, environment, role, expected outcome and observed outcome for each open row. The source plan is `Docs/Haawks_Decloud_Execution_DP.txt`. The five backend suites and one web suite are detailed in report 02. This assessment covers implementation evidence. Figma approval and client sign-off were outside the review.
