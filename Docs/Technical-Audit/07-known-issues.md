# Open issues and closure criteria

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

The roles below are suggested owners. Each item has a specific closure check so a subsequent audit can record what changed.

| ID | Finding | Suggested owner | Closure evidence |
|---|---|---|---|
| A01 | Web production build fails on the login stylesheet import | Frontend | Successful production build from the release checkout and a rendered login page. |
| A02 | Core permits fallback identity context. Shared-environment signing configuration remains unverified. | Backend and platform | Verified identity required on all exposed core routes. Deployment rejects absent signing configuration. |
| A03 | Client-file metadata lacks explicit route permissions and authoritative firm assignment. | Backend | Authorised creation persists the correct firm. Role, client and firm isolation checks pass. |
| A04 | Concurrent audit completeness and per-firm verification remain unproven. | Backend and QA | Reconcile expected events across simultaneous identity and core writes. Verify scoped output and handling of write failures. |
| A05 | Database lifecycle and session behaviour lack a current integration run. | Platform and QA | Retain migration histories, health results, session expiry and revocation outcomes from an isolated environment. |
| A06 | Browser acceptance for account states and role navigation remains open. | Frontend and QA | Complete the Sprint 2 journeys with admin, restricted staff and suspended test accounts. |

A01 blocks a web release. A02 and A03 require resolution before exposing protected data. A04–A06 describe the evidence still needed for audit and sprint acceptance.
