# Backend API coverage

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

The controller inventory below records operations present in source. HTTP status codes, tenant isolation and persistence for a running deployment require separate integration evidence.

| Controller base | Operations present | Access or behaviour to verify |
|---|---|---|
| `/api/v1/auth` | Register, login, send and verify OTP, request and verify login code, request and verify email code, refresh, logout, change password and revoke sessions | Confirm account state transitions, expiry and revocation against real persistence. |
| `/api/v1/firms` | Create, get by ID, list | Controller declares firm write/read permissions. Verify caller-to-firm membership. |
| `/api/v1/team` | List/add members, assign role, set member password, list/create roles | All six handlers declare user management permission. Verify admin actions stay inside the selected firm. |
| `/api/v1/client-files` | Create, get by ID, list metadata | Tenant filtering exists. Controller has no explicit permission annotation. Create supplies a generated firm ID. Review ownership before using real client records. |
| `/api/v1/audit` | List events and verify chain | Both handlers declare user management permission. Verify intended firm visibility for both operations. |

**Evidence boundary.** AuthControllerTest passed five tests. The two core suites cover permission logic and supporting types. No live HTTP response matrix was collected. The client-files endpoints shown here manage metadata. A document upload and processing workflow requires further components.
