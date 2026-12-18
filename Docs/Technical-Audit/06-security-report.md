# Security and data boundaries

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

This is a defensive source review. The findings below identify controls whose implementation or assurance is incomplete. External reachability was not tested.

| Finding | Evidence and impact | Required outcome |
|---|---|---|
| Trusted request context | JwtContextFilter verifies a bearer token when present. AuthInterceptor can derive context from headers when verified claims are unavailable. CoreWebMvcConfig applies these interceptors to API routes. | Require authenticated context on external routes and deny requests when required claims are absent. Verify deployment ingress and application enforcement together. |
| Client-file permissions and ownership | ClientFilesController declares no permission annotation. RBACInterceptor skips unannotated handlers. ClientFileService scopes reads to tenant and assigns a generated firm ID on create. | Bind records to an authorised firm and client. Enforce read/write permissions and scoped access consistently. |
| Signing secret configuration | Core JWT verification defines a built-in signing-secret fallback. The deployed setting was not inspected. | Shared environments should require a provisioned secret and fail startup if it is missing. |
| Audit completeness and isolation | AuditRecorder chooses the chain head by tenant. Its lock is process-local and write errors can be logged without recording an event. The schema includes a unique tenant/sequence index. | Demonstrate complete event capture across concurrent writers and confirm the per-firm evidence requirement. Define how failed writes are retried or surfaced. |
| Session and OTP assurance | TokenService and OtpService contain revocation and cooldown logic. A resend cooldown alone does not establish a failed-verification limit. | Verify expiry, invalidation, attempt limits and the effective permissions of a suspended or removed user. |

Audit hashes can support consistency checks for recorded events. A successful check alone cannot account for omitted events or provide independently signed evidence. Assess those separately against F10.
