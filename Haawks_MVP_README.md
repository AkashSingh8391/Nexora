# Haawks Decloud — MVP Build README

## What We're Building

Haawks Decloud is an **encrypted, audit-ready cloud storage platform for UK accountancy practices (5–15 staff)**. It sits beneath the tools firms already use — Microsoft 365, Xero, Google Drive, Dropbox — automatically capturing, classifying, and sealing client documents into one client-organised file. It adds client onboarding, e-signature, payment-locked delivery, an email workspace, chat, and regulator-ready evidence packs on top of a retention engine.

**Guiding principle:** Firms keep their existing tools. Haawks sits beneath them as the controlled storage and evidence layer — read-only against every connected system, no rip-and-replace, no staff retraining, no client accounts.

---

## Delivery Model

**11 Sprints × 5 Working Days = 55 Working Days**

Every sprint follows the same rhythm:
- **Day 1:** Planning + UX/Figma + Technical Finalization
- **Day 2:** Development (frontend, backend, database, integrations in parallel)
- **Day 3:** Development + Integration (connect components, code review, tighten integration)
- **Day 4:** Internal QA + Staging (functional, permission, API, UI, error-handling checks → stable build on staging)
- **Day 5:** Demo + Client Testing + Reporting (end-to-end demo, client tests, feedback captured)

**Definition of Done:** Built → code reviewed → integrated → internally QA tested → deployed to staging → demonstrated end-to-end → client tested → fixes applied → retested → approved. Coding is not the finish line.

**Release path:** Development → QA → Staging → Client Approval / UAT → Production

---

## Technology Stack

### Backend
| Technology | Purpose | Why |
|---|---|---|
| **Java / Kotlin (Spring Boot)** | Core domain and platform services: core application, identity & RBAC, retention & lifecycle, billing, audit service, security, compliance workflows, System Admin platform | Existing team expertise; mature enterprise platform for auth, compliance, and transactional logic; core never split across languages |
| **Go** | Desktop sync agent, high-concurrency file-transfer services, connector/ingestion transfer paths | Lightweight concurrency and low per-connection cost; suits thousands of simultaneous transfers |
| **Python** | AI workloads only: OCR, embeddings, document classification, semantic-search model | Aligns with ML ecosystem; kept strictly off the hot request path |

### APIs & Communication
| Technology | Purpose | Why |
|---|---|---|
| **gRPC** | Internal service-to-service calls where latency matters | Low-latency internal calls |
| **REST / JSON** | External APIs behind the gateway | Simple, standard external interface |
| **Apache Kafka** | Single durable event backbone and work queue for all async work: capture, OCR, classification, indexing, audit hashing, sync fan-out, plus retained training signals for AI | Durability, replay and partitioned parallelism; built to store and replay large event volumes over time (audit and future AI retraining); crash-under-load design |
| **Temporal** | Orchestrates long-running, multi-step processes: ingestion, AI classification, connector sync, retention/disposal review, verification, large backfills, evidence-pack generation | Durable workflow state and retries; survives worker failures and resumes from last step; removes error-prone hand-built state machines |
| **WebSockets** | Near-real-time cross-device sync push and realtime chat delivery | Low-latency push with durable change feed; offline devices catch up on reconnect |

### Data Stores (Polyglot Persistence)
| Technology | Purpose | Why |
|---|---|---|
| **PostgreSQL** | Authoritative, transactional metadata: firms, users, files, folders, versions, retention rules, share links, subscriptions, audit-event records | Strong transactional guarantees; row-level security enforces tenant isolation in the engine itself; read replicas and partitioning for scale |
| **S3-compatible object storage** | All file blobs and versions (Smart Drive ciphertext; Vault client-side ciphertext) | Effectively unbounded, durable, cost-efficient; multipart transfer, lifecycle and server-side encryption; portable across UK providers; file traffic scales with store, not app instances |
| **OpenSearch** | Full-text content index (including OCR text) and metadata search — Smart Drive only | Proven full-text relevance, filtering and aggregation; horizontally sharded |
| **Vector store (pgvector → Qdrant / Milvus)** | Embeddings for semantic search and AI classification — Smart Drive only | Approximate-nearest-neighbour search at scale; start in Postgres (pgvector) and extract to dedicated vector DB as volume grows |
| **Redis** | Caching, session/token state and revocation lists, rate-limit counters, ephemeral locks | Low-latency in-memory access; enables stateless services and offloads primary stores |

### AI & Search
| Technology | Purpose | Why |
|---|---|---|
| **Self-hosted open models on UK-resident GPU** | OCR, embeddings, document classification, semantic search, firm-specific AI adaptive filing model | UK residency — client documents must never reach a US model; models run inside the secure boundary, process plaintext only transiently in memory, persist only derived artefacts |

### Encryption, Keys & Platform Security
| Technology | Purpose | Why |
|---|---|---|
| **AES-256-GCM** | Encrypts each Smart Drive file blob with a per-object data key | Authenticated encryption; per-object keys wrapped by tenant key give cryptographic per-tenant isolation |
| **Envelope key hierarchy on HSM-backed KMS** | Root key → per-tenant KEK → per-object DEK, with rotation | Rotation re-wraps keys instead of re-encrypting all data; least-privilege and audited; Vault and E2EE keys never exist server-side |
| **Argon2id** | Password hashing and on-device derivation of the Vault master key | Memory-hard and resistant to GPU/brute-force cracking; secrets never stored in clear |
| **Client-side zero-knowledge encryption (Private Vault)** | Vault content encrypted on device before upload; per-file keys wrapped by on-device master key | Makes the privacy boundary a cryptographic guarantee — no key on the server, no bug or compromised admin can read Vault content |
| **HashiCorp Vault** | Secrets, API tokens and connector OAuth tokens | Kept out of code and config, and rotated |
| **TLS 1.2 / 1.3 (+ mTLS internally)** | Encryption in transit: client-to-edge and service-to-service | Modern cipher suites; certificates auto-managed and rotated |

### Audit Integrity
| Technology | Purpose | Why |
|---|---|---|
| **Append-only audit store + Merkle hash-chain** | Immutable, tamper-evident event log; each event stores its own and the previous event's hash | Any alteration breaks the chain; no role can edit or delete — correction is only ever an appended event |
| **Blockchain anchoring — public EVM chain (Polygon)** | Anchors batched Merkle roots for independent verification | Only non-reversible, salted hashes go on-chain (never data); a regulator can verify integrity without trusting Haawks; batching means cost scales with anchoring frequency, not event volume |

### Clients & Sync
| Technology | Purpose | Why |
|---|---|---|
| **React + TypeScript (web)** | Primary desktop-first responsive UI, served via a backend-for-frontend | The main working surface for firms |
| **Native Swift (iOS) & Kotlin (Android)** | The mobile apps | Secure-enclave / keystore key handling, biometrics and background capture require native clients |
| **Go desktop sync agent (Windows / macOS)** | Watches and mirrors selected folders; reliable, resumable local sync | Lightweight native agent for robust background transfer |
| **CRDTs** | Automatic merge of structured, platform-controlled data (notes, comments, chat, tasks, metadata) | Independent edits converge deterministically without user intervention — used only where merging is safe |
| **Version-based conflict resolution** | Conflicts on binary documents (PDF, Office, images, video) | Arbitrary formats can't be merged reliably, so both versions are preserved and the user chooses — the proven Dropbox/OneDrive approach |

### Platform, Infrastructure & Operations
| Technology | Purpose | Why |
|---|---|---|
| **Kubernetes** | Container orchestration with horizontal pod autoscaling | Portable compute substrate; scale by adding instances rather than enlarging machines |
| **Terraform + GitOps** | Infrastructure as code and reproducible environments | Reviewable and auditable; a provider migration becomes a controlled change, keeping hosting reversible |
| **CI/CD (GitHub Actions / GitLab CI)** | Automated build, test, static analysis, dependency/container/secret scanning and IaC-policy gates | A failing gate blocks release, so quality and security are enforced automatically |
| **OpenTelemetry · Prometheus · Grafana · Loki/OpenSearch · Sentry** | Operational observability: traces, metrics, dashboards, logs and errors | Keeps the platform healthy and contains no client file or chat content |

### External Integrations & Providers
| Technology | Purpose | Why |
|---|---|---|
| **Microsoft Office for the web (WOPI)** | In-place editing and co-authoring of Smart Drive Office files | Edit without downloading; changes save back as the authoritative version; Vault files never opened server-side |
| **Connector APIs via OAuth** | Inbound file and metadata capture from the firm's existing tools (OneDrive/SharePoint, Google Drive, Dropbox, Gmail/M365/IMAP, Sage/Xero/QuickBooks/FreeAgent, Clio/LEAP/DPS, EMIS/TM3, Intelliflo/Iress) | The user authorises through the provider's own login; Haawks never stores third-party passwords; one generic framework so new connectors are configuration, not architecture |
| **PCI-DSS payment provider + UK Bacs Direct Debit provider** | Card handling and recurring billing | Haawks never holds card data — it is tokenised by the provider; billing metadata kept UK-resident |
| **End-to-end encryption (client-held keys) + push notifications** | E2EE 1:1 and group chat, and push delivery for critical notifications | Only participants can read chat — the server relays ciphertext and stores metadata only; security- and billing-critical notifications always delivered |

---

## Sprint-by-Sprint TODO Checklist

---

### SPRINT 1 — Foundation + Application Shell (Days 1–5)

**Goal:** A stable project foundation is ready for feature development without repeatedly rebuilding core architecture.

**Figma focus:** Design system direction, application shell, navigation, common components and common states.

**Technology:** Spring Boot (Java/Kotlin) for backend; React + TypeScript for frontend; PostgreSQL for metadata; Kafka for event backbone; Kubernetes + Terraform for infra; CI/CD pipeline; OpenTelemetry for observability.

#### TODO
- [ ] **Repository & branching strategy** — mono-repo or structured multi-repo; branch naming conventions; PR process; trunk-based or git-flow
- [ ] **Frontend application foundation** — React + TypeScript project scaffold; routing; layout shell; state management; API client layer; BFF pattern
- [ ] **Backend application foundation** — Spring Boot project scaffold; module structure (identity, core, audit, billing, admin); package conventions; exception handling framework
- [ ] **Database foundation & migrations** — PostgreSQL schema setup; migration framework (Flyway/Liquibase); seed data for reference tables; connection pooling
- [ ] **Development, QA and staging environments** — Kubernetes namespaces or separate clusters; environment configs; database per environment; feature flags for environment-specific behaviour
- [ ] **Initial CI/CD** — GitHub Actions or GitLab CI pipeline: lint → test → build → deploy; quality gates that block release on failure; container image scanning
- [ ] **API conventions** — REST/JSON for external; gRPC for internal service-to-service; OpenAPI/Swagger docs; consistent error response format; versioning strategy; request/response DTOs
- [ ] **Logging and error tracking foundation** — Structured logging (JSON); correlation IDs across services; Sentry integration; log levels and PII scrubbing rules; audit trail log schema defined
- [ ] **Core design system** — Colour palette, typography, spacing, iconography, component library (buttons, forms, tables, modals, toasts, empty states, loading states, error states)
- [ ] **Application shell and navigation** — Sidebar/top nav; role-based menu visibility; responsive layout; breadcrumbs; page transitions; 404/403/500 error pages

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 2 — Account, Authentication, Roles & Access (Days 6–10)

**Goal:** Users can authenticate and reach the correct experience based on their role and permissions.

**Figma focus:** Login, verification, account states, role navigation and access-denied states.

**Technology:** Spring Boot (identity module); PostgreSQL (users, roles, permissions, sessions); Redis (session/token state, rate limits, revocation); Argon2id (password hashing); TLS 1.2+; API gateway + WAF.

#### TODO
- [ ] **Sign in / account access** — Email + password login form; validation; error states (invalid credentials, locked account); "remember me" option; OTP-based login alternative
- [ ] **Verification / session handling** — Email OTP verification flow; session creation and management; session token format (JWT or opaque); session expiry and refresh; concurrent session limits; session auto-lock timer (5/10/30 min configurable)
- [ ] **User and firm relationship** — User belongs to exactly one firm; firm creation at signup; firm-level data isolation (row-level security in PostgreSQL); firm metadata (name, address, profession, billing contact)
- [ ] **Role identification** — Four roles: End User (Staff), Firm Admin, Client (external), System Admin (Haawks); role assigned at invite; role enum in database; role display in UI
- [ ] **Server-side authorization / RBAC** — Permission matrix per role; server-side enforcement on every request (never trust client); permission checks in API gateway + service layer; granular permissions for: file CRUD, sharing, billing, team management, audit export, admin actions
- [ ] **Role-based navigation** — Menu items filtered by role; Firm Admin sees team/billing/governance menus; End User sees file/client/search menus; System Admin sees verification/governance/platform menus; Client exchange is separate surface entirely
- [ ] **Account / error states** — Verification pending (limited mode, client-document features locked); rejected (with reason, re-submission path); account suspended; access-denied screens with clear messaging; 404/403 handling
- [ ] **Required security / audit events** — Login success/failure; logout; OTP/MFA events (success/failure); session start/terminate; password reset; permission-denied failures; role/permission change — all immutable, timestamped, hash-chained in audit trail

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 3 — Smart Drive + Client Files (Days 11–15) ⬅ UPDATED

**Goal:** Staff manage client documents through a structured Smart Drive experience, share files externally through controlled links, and recover prior versions or deleted items without risk to retained records.

**Figma focus:** Dashboard, client list, client detail, client file, document list, upload, share-link and version/recycle-bin states, empty/error states.

**Technology:** Spring Boot (file service, folder service); PostgreSQL (files, folders, versions, share links, deletion records); S3-compatible object storage (file blobs, encrypted with AES-256-GCM per-object keys); Redis (caching, rate limits); Kafka (file lifecycle events); React + TypeScript (file browser UI, upload component, preview).

#### TODO
- [ ] **Client structure** — ClientParty entity (id, firm_id, name, emails, phone, client_type, status active/disengaged + date); one client file per client; client file aggregates documents, email threads, chat, checklist progress, signature items, locks; client detail page
- [ ] **Client files** — Client file creation at signup and on-demand; client file listing (staff view); client file detail with document-status strip (requested/received/signed/locked/paid/archived); search within a client file
- [ ] **Folder structure** — Accountancy folder template auto-generated (client + tax year with standard sub-structure); manual folder creation, rename, move (drag-and-drop), copy, delete; manual folders coexist with template; interface never organises primarily by source system
- [ ] **Document metadata** — Document entity (id, folder_id, client_id, name, type, version, checksum, source, taxonomy_category, retention_class, disposal_date, hold_flag, lock_ref, environment); provenance badge on every document; seal status indicator; source system badge
- [ ] **Upload / download** — Multi-file upload with per-file progress (drag-and-drop + file picker); upload into pre-assigned client file or general inbox tray; any common file format (PDF, DOCX, XLSX, JPEG, PNG, ZIP, MP4, MP3, etc.); download of permitted files; download logged in audit trail
- [ ] **File permissions** — Permission inheritance from role; Firm Admin can do anything; End User can access own files + shared folders; permission check on every file operation server-side; permission-denied events logged
- [ ] **File status** — Status tracking per file (uploaded, catalogued, captured, classified, filed, pending review, locked, archived); status visible in UI; status transitions audited
- [ ] **Basic document actions** — Rename; move; copy; duplicate (all subject to retention and legal-hold rules; all audit-logged with prior state recorded); starring/favourites; sort (name, date, type, client); list/grid views; bulk selection for move/copy/delete/download
- [ ] **Storage integration** — S3-compatible object storage for all file blobs; multipart upload for large files; server-side encryption (AES-256-GCM per-object keys wrapped by per-tenant KEK); storage usage display (used vs quota) on dashboard
- [ ] **Share links: generation, permissions, expiry** — Generate shareable link per file or folder; permissions: View Only or Download; expiry date/time within admin-set maximums; link creation audited
- [ ] **Share links: password, revocation, access log** — Optional password protection on links; revocation of any active link; Shared Links management view (list, filter, revoke); link access analytics (who/where known, when, count; anonymous-external labelled; preview-bot hits filtered); external recipients view/save without account creation; all link access audited
- [ ] **Per-viewer dynamic watermarking (policy-based)** — Dynamic watermark overlay showing viewer identity + timestamp on shared-link and client-exchange viewing; Firm Admin sets protection by policy (by folder or document sensitivity); enforced server-side
- [ ] **Automatic version history on file change** — New version created automatically on every change (upload of replacement, re-upload after edit, capture of changed source file); version record: author, timestamp, originating source/device, change note; version numbering
- [ ] **Version view / restore** — View full version history for any file; preview or download any previous version; restore any previous version as current without losing intervening versions; name/label significant versions ("signed", "filed with HMRC")
- [ ] **Recycle bin with recovery window** — Delete moves files/folders to recycle bin; configurable recovery window before permanent disposal; retention-protected documents refuse deletion with clear message; restore to original or chosen location; restore whole deleted folder with contents and version history
- [ ] **Retention-aware delete protection** — Documents under active retention cannot be deleted by any firm role until expiry or authorised override; legal hold overrides everything; deletion, restoration and permanent-disposal events recorded in audit trail; sealed deletion certificate on confirmed disposal

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 4 — Document Capture, Processing & Classification (Days 16–20)

**Goal:** Documents can move from capture to reviewed and filed status through one connected workflow.

**Figma focus:** Processing, classification result, review queue, document review, correction, error/success states.

**Technology:** Spring Boot (capture service, classification service); Python (OCR engine, embeddings model, classification model on UK-resident GPU); Kafka (capture events, OCR jobs, classification jobs); OpenSearch (content indexing); PostgreSQL (classification records, review queue, capture log); Temporal (orchestration of capture pipeline); Redis (job queues, caching).

#### TODO
- [ ] **Capture / upload** — Unified capture entry point for all sources (upload, connector, backfill, bulk import, client upload); provenance envelope created at capture (source system, source record ID, original path, associated client, capture timestamp, connector version); envelope sealed with file; duplicate detection by content hash (same content via different routes links as one document with multiple provenance records)
- [ ] **Processing pipeline** — Single pipeline: capture → provenance envelope → classification → client file → retention class → seal; pipeline orchestrated by Temporal for durability and retry; each step logged; pipeline status visible per document; error/retry handling with backoff
- [ ] **Document status** — Status tracking through pipeline: pending → captured → processing → classified → filed → sealed; status visible to staff; status transitions audited; failed items clearly flagged with reason and retry option
- [ ] **Metadata** — Extract key entities during classification: client, period, amounts, deadline dates; metadata stored for search filters and retention triggers; source metadata preserved (original path, connector version, capture timestamp)
- [ ] **Classification** — AI classification against fixed taxonomy: identity/AML; engagement letters; source financial records; compliance outputs; filing evidence; client approvals & signatures; working papers; advice & correspondence; internal firm records; confidence score with each classification; client/matter matching using contact lists + extracted entities (names, references, periods, addresses); corrections feed back to improve matching accuracy
- [ ] **Confidence / review state** — High-confidence items file automatically; low-confidence items enter review queue; confidence threshold configurable; proposed classification shown with confidence indicator
- [ ] **Review queue** — Low-confidence items displayed with context (original path or message subject); staff can confirm, correct (teach classifier), or bulk-assign selection to a client; review queue count on dashboard; review actions logged in audit trail
- [ ] **Staff correction** — Single-item correction: confirm proposed classification or correct client/category; bulk-assign: select many → assign to client/category; corrections recorded and fed back to improve matching accuracy; AI vs human decision logged
- [ ] **Final placement** — Document filed into correct client file and folder per accountancy template; retention class applied automatically; document sealed (digest recorded in audit event inside hash chain, covered by Merkle root); seal status visible on document
- [ ] **Error / retry handling** — Failed classifications retry with backoff; failures never silent; per-file and per-connector status always visible; capture log shows sync failures and outcomes; reconciliation summary per backfill (source count vs captured vs pending review vs failed)

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 5 — Connectors + Backfill / Capture (Days 21–25) ⬅ UPDATED

**Goal:** External documents enter the platform through supported connectors, and firms can additionally bring a server or NAS archive under management through bulk import — both flowing into the same processing pipeline.

**Figma focus:** Connector setup, authorization, status, backfill progress, "Import archive" flow and reconciliation report, reconnect/error states.

**Technology:** Spring Boot (connector framework, connector orchestration); Go (high-concurrency connector transfer paths); Kafka (connector events, capture events); PostgreSQL (connector configs, connector events, catalogue items, backfill records); S3 (captured blobs); OAuth libraries for M365, Xero, Google Drive, Dropbox; Temporal (backfill orchestration, bulk import orchestration); HashiCorp Vault (OAuth token storage, encrypted at rest).

#### TODO
- [ ] **Connector authentication / consent** — OAuth flow for Microsoft 365 (delegated per-user), Xero, Google Drive, Dropbox; plain-language consent screens ("Haawks can see and copy documents from your Xero; it can never edit or delete anything in your Xero"); consent and scope grant recorded in audit trail; folder/account/mailbox selection with include/exclude and sensible defaults; skip any connector step with cost-of-skipping shown and persistent dashboard prompt until at least one connected
- [ ] **Connection status** — Per-connector status display (connected, syncing, error, disconnected, token expired); token expiry/revocation detected and surfaced prominently (dashboard banner + notification); silent connector failure treated as severity-1 defect; reconnect flow
- [ ] **Document discovery** — List available documents/folders from connected source; metadata-first catalogue (lightweight metadata indexed immediately so firm gets one searchable view); catalogued items clearly distinguished from captured items in UI; "capture on touch" — opening/downloading/sharing a catalogued item captures it through the standard pipeline
- [ ] **Backfill** — Optional bulk historical capture per source at connection or later; scoped by date range/folder; background execution with progress view; hash de-duplication; checksum verification; resumable and retryable; never silent; client files created from Xero contact list before backfill begins; unmatched items → review queue (never a junk pile); reconciliation summary per backfill (source count vs captured vs pending review vs failed); rate-limit throttling per source (especially Xero per-minute and per-day caps); backfill runs through identical pipeline as live captures
- [ ] **Capture** — Automatic capture of newly added or changed files via change notifications (webhooks) where provider supports them + polling fallback (so new documents appear within minutes); Graph change notifications for M365; de-duplication by content hash on capture; connector events recorded in standard schema (invoice status changes from Xero at minimum; schema accommodates future filing events and deadlines)
- [ ] **Background processing** — Kafka-backed durable capture queue; Temporal orchestration of capture pipeline steps; progress visible per file; capture status always visible (synced / pending / failed); alert on failure rather than silent; retries with exponential backoff; durable queue so nothing lost if device/source goes offline
- [ ] **Retry / error handling** — Failed transfers retry with backoff; failures surfaced with reason; per-connector and per-file status always visible; sync and capture outcomes recorded in audit trail
- [ ] **Connector status** — Health monitoring dashboard; connector event logging; broken/revoked token detection; disconnect flow (captured files remain in Haawks; live sync stops; clearly stated to user)
- [ ] **Bulk archive import: folder tree / drag-drop** — Firm Admin drags entire folder trees from server/NAS archive into Haawks; background processing identical to backfill; original folder path preserved in provenance envelope and used as classification hint; bulk-assign in review queue for clusters of same-client items
- [ ] **Bulk archive import: ZIP upload** — ZIP archive upload of historical documents; background, resumable, de-duplicated by content hash against everything already captured, checksum-verified; reconciliation report per import (files received vs filed vs pending review vs failed); firm never required to pre-organise archive
- [ ] **Resumable, de-duplicated, checksum-verified** — Large imports can be paused and resumed; content hash de-duplication across all sources (connector + backfill + bulk import + manual + client upload); checksum verified on every file; integrity mismatch flagged; nothing fails silently
- [ ] **Reconciliation report per import** — After every backfill and bulk import: source item count vs captured vs pending review vs failed; failures listed; completion summary screen ("N documents across M clients organised and sealed"); generation and export are audit events

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 6 — Staff Daily Work + Search / Review (Days 26–30)

**Goal:** Staff complete a core daily document workflow end-to-end.

**Figma focus:** Staff home, client navigation, search, filters, document detail, review and action states.

**Technology:** Spring Boot (search service, document actions service); OpenSearch (full-text content index with OCR text, metadata filters); PostgreSQL (search metadata, activity records); React + TypeScript (dashboard, search UI, document detail, review queue UI); WebSockets (real-time dashboard updates).

#### TODO
- [ ] **Home / dashboard** — Recent client files; capture log highlights; review-queue count badge; unread email/chat badges; storage usage indicator; connector health status; upcoming retention reviews; externally shared links count; compliance-gap flags [P2]; quick actions (upload, request documents, create client)
- [ ] **Client access** — Client list with search/filter; client detail page with document-status strip (requested/received/signed/locked/paid/archived); client file with documents grouped by taxonomy category; each document badged with provenance and seal status; client's email threads and chat accessible from client file; linked work groups visible
- [ ] **Search and filters** — Full-text search across all stored Smart Drive files (PDF, Office, images via OCR); filters: client, category, type, date range, source platform, retention class; relevance ranking with snippets and jump-to-match in preview; permission-filtered results (user only sees matches in files they can access); saved searches and smart views; starred/favourited results
- [ ] **Document discovery** — Browse by client → folder → document; breadcrumb navigation; sort (name, date, type, client); list/grid view toggle; bulk selection; document preview in-app (PDF, Office, images) with provenance badge, seal status, version history and activity visible alongside preview; in-place editing by download-edit-reupload (new version created)
- [ ] **Document review** — Review queue with proposed classification, confidence score, original path/subject as context; confirm, correct (teach classifier), or bulk-assign; review queue items filterable; review actions logged in audit trail
- [ ] **Review actions** — Confirm classification; bulk-assign to client/category; re-trigger classification; mark as reviewed; review queue resolution tracked (single vs bulk); classification correction rate visible in analytics
- [ ] **File / update actions** — Rename; move; copy; duplicate; star/favourite; download; share (generate share link); delete to recycle bin; version history access; restore previous version; all subject to retention and legal-hold rules; all audit-logged with prior state recorded
- [ ] **Permissions** — Permission check on every file view, edit, delete, share, download; permission-denied events logged; Firm Admin can access all firm files; End User can access own files + explicitly shared folders; client-uploaded documents never lockable (data-model enforcement)

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 7 — Client Document Request + Client Upload (Days 31–35) ⬅ UPDATED

**Goal:** The firm can request documents; the client can provide them by camera scan in the branded native app or by magic link in any browser; and the firm can review and complete the request.

**Figma focus:** Firm request, checklist, client access/magic-link, native app capture and checklist screens, push notification states, upload status, error/success states.

**Technology:** React + TypeScript (request creation UI, checklist UI, firm-side review); Native Swift (iOS client app) + Kotlin (Android client app) — camera-first capture with edge detection, multi-page scan, push notifications; Spring Boot (document request service, checklist service, exchange token service); PostgreSQL (document requests, checklist items, exchange tokens, upload records); S3 (client upload blobs); Kafka (notification events); Redis (rate limits, ephemeral token state); Firebase Cloud Messaging / APNS (push notifications); Temporal (reminder scheduling).

#### TODO
- [ ] **Request creation** — Firm Admin or End User creates document request; selects client; chooses template (client-type: limited company / sole trader / partnership; or work-type: VAT registration, self-assessment, R&D claim, etc.); templates firm-customisable with accountancy defaults; items addable/removable per request; request sent to client
- [ ] **Checklist** — Per-item checklist generated from template; items: identity documents, proof of address, engagement letter, prior-year records, authorisations; per-item state (requested / received / verified / overdue); checklist progress visible to firm in real time; signature steps embeddable in checklist (engagement letter generated, sent, signed, filed within onboarding)
- [ ] **Client access** — Client receives invitation carrying both app path and magic-link path; magic link is tokenised, expiring, rate-limited, abuse-monitored; optional email-OTP verification per firm policy; client sees checklist in any modern browser; client with no smartphone/app uses magic link; expired links re-issue from client file; no client account creation, password or app install ever required to complete a flow
- [ ] **Client upload** — Client uploads against each checklist item; camera-first capture with edge detection and multi-page scanning (native app); file picker (browser/magic link); each upload enters the standard pipeline (classification, retention, sealing) and ticks its checklist item; firm can upload on client's behalf with provenance recording who uploaded; upload progress visible; error/success states
- [ ] **Request status** — Firm sees live per-client progress (requested/received/signed/locked/paid/archived strip); request status view showing all outstanding items across all clients; completion tracking; request marked complete when all items received
- [ ] **Notifications / reminders** — Automatic reminders per outstanding item on firm-configured schedule; reminders stop per item on receipt; all reminders logged; push notification in client app + email; reminder schedule configurable per firm
- [ ] **Completion tracking** — Completed checklist marks client fully onboarded; completion event logged; completion triggers absence-based flagging [P2]; firm sees onboarding completion rate
- [ ] **Native iOS/Android app build** — Branded client mobile app (firm's name and logo); iOS (Swift, secure enclave) and Android (Kotlin, keystore); app is the richer experience, magic link is guaranteed fallback; app install path in invitations
- [ ] **Camera-first capture, edge detection, multi-page scan** — Camera opens directly from checklist; automatic edge detection and perspective correction; multi-page document scanning; image enhancement; preview before upload; upload progress; supports PDF, JPEG, PNG output
- [ ] **Push notifications** — Push for new document requests, reminders, upload confirmations, signature requests, payment-lock notices, chat messages; configurable sound, vibration and preview (show/hide content); Do Not Disturb schedule; delivery outcomes recorded in audit trail
- [ ] **Firm branding (name, logo)** — Client app branded per firm (name, logo, colours); magic-link emails branded with firm name; exchange branded with firm identity — for the firm's clients this surface is the firm, not Haawks

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 8 — Email Workspace + Communication (Days 36–40)

**Goal:** Defined email and communication workflows operate end-to-end.

**Figma focus:** Email list/detail, attachment/association flow, conversation list, chat and notifications.

**Technology:** Spring Boot (email workspace service, chat service, notification service); Microsoft Graph API (delegated OAuth per user mailbox); PostgreSQL (email threads, messages, conversations, notification records); Kafka (email events, notification events); Redis (rate limits, ephemeral chat state); WebSockets (realtime chat delivery, near-real-time inbox updates); React + TypeScript (email UI, chat UI, notification centre); E2EE (client-held keys for chat; server relays ciphertext, stores metadata only).

#### TODO
- [ ] **Email workspace** — Full inbox rendered inside Haawks over Microsoft Graph; inbox and standard folders; unread states; conversation threading; near-real-time updates via Graph change notifications + polling fallback; read, reply, reply-all, forward, compose; drafts persist to mailbox via Graph (visible in Outlook too); send-as-self; Haawks never hosts mail and never becomes the mail server; mailbox remains authoritative in Microsoft 365; inbox load and message open match Outlook-on-the-web responsiveness
- [ ] **Email detail** — Message view with threading; attachment viewing; client-link indicator; message metadata (sender, recipients, time, client association); reply/compose from message view; draft saving
- [ ] **Attachment handling** — Attachments viewable in email; attachments from client-linked messages captured and sealed into Haawks storage; non-client-linked attachments render live and are not permanently stored; compose from client file: attachments default to sealed share links (payment-lock-aware), plain attachment as firm-allowed fallback
- [ ] **Client / document association** — Auto-link messages to client files by matching correspondents against client contacts (from connected Xero contact list + extracted entities); client-linked messages/threads appear in client file; only client-linked messages and attachments captured, classified and sealed into Haawks; non-client mail renders live and is not permanently stored; manual link/unlink of any thread to a client (logged, feeds matching accuracy)
- [ ] **Search** — Search within email workspace (subject, sender, body); search across email + documents unified; email search results permission-filtered
- [ ] **Staff / client chat** — Real-time 1:1 staff chat with delivery/read receipts; internal staff group chat (create, name, photo, description, member list, group admin controls: add/remove, restrict send, promote/demote admins, leave, mute); firm-client 1:1 chat (client side in client app, anchored to client file); text, images, PDFs, documents, Haawks share links; quoted replies; forwarding within firm; delete-for-me/delete-for-all within window; starring; in-conversation keyword search; mute; documents shared into any chat travel as Haawks links (access-logged, payment-lock-aware, never unmanaged copies); E2EE for all chat; chat activity logged at metadata level only (no content logging)
- [ ] **Notifications** — Transactional notifications: signature requests, payment-lock notices, document-request invitations and reminders, upload confirmations, staff invitations, verification outcomes, security alerts, billing events, chat messages; delivered by email (dedicated transactional provider, SPF/DKIM, firm-branded templates) and push in client app; delivery outcomes recorded (type, recipient, timestamp, delivery outcome); user-configurable notification preferences by channel and type; security- and billing-critical messages always delivered regardless of preferences
- [ ] **Permissions** — Staff can only access their own mailbox + shared mailboxes [P3]; client-linked content visible to relevant staff; chat participants determined by group membership or client relationship; permission check on every message action

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 9 — E-Signature + Payment-Locked Delivery (Days 41–45)

**Goal:** The platform supports end-to-end signature handling and controlled delivery of payment-locked content.

**Figma focus:** Signature request/signing/completion, locked document, payment/confirmation and unlock states.

**Technology:** Spring Boot (signature service, payment-lock service); PostgreSQL (signature requests, signature evidence, deliverable locks, audit events); S3 (signed document blobs, evidence packages); Kafka (signature events, lock events); React + TypeScript (signature request UI, signing UI, lock management UI); client app (signing flow, lock viewing).

#### TODO
- [ ] **Signature request** — "Send for signature" action on any Smart Drive document; select signer(s) with signing order; optional message; request expiry; signature request created and logged; request visible to sender with status tracking
- [ ] **Recipient handling** — Signature request delivered through Client Exchange (app + magic link); signer verifies email (OTP per firm policy); views document (viewing logged); signs by click or drawn mark with explicit intent statement ("I agree to sign this document"); multi-signer requests proceed in order; expiry, decline-with-reason, reminders and sender cancellation supported
- [ ] **Client signing / approval** — Signing interface in client app and magic-link browser; document preview; click-to-sign or draw signature; intent statement confirmation; identity assertion (verified email, phone where used); signing completed event logged
- [ ] **Status / reminders / completion** — Signature request status: sent → viewed → signed → declined → expired; reminders sent on schedule; sender can cancel; all state transitions logged; completion notification to sender and signer
- [ ] **Required audit records** — Evidence package generated per completed signature: document hash before/after, signer identity assertion, timestamp, IP, user agent, intent statement, full request-to-completion event chain; evidence package sealed via audit trail (digest recorded in hash chain, covered by Merkle root); final PDF stamped with signature representation and unique reference resolving to evidence package; signed document and evidence file filed in client file under approvals & signatures; protected by retention and exportable in evidence packs
- [ ] **Payment-lock state** — Firm user marks a firm-created deliverable as locked-until-paid; links to invoice reference, amount, currency; lock state recorded and sealed in audit trail; lock visible to firm staff; client sees name + invoice + amount + lock state on Client Exchange; content not previewable, downloadable or shareable while locked — on any surface including share links and email attachments
- [ ] **Client visibility** — Client sees locked deliverable with clear lock message ("Your 2025 accounts are ready - pay invoice #214 (£450) to access"); cannot preview, download or share locked content; lock state respected everywhere (share links, email attachments, client app, magic link)
- [ ] **Payment/confirmation state & manual unlock** — Firm marks paid → deliverable unlocks and client notified; "unlock anyway" override with mandatory reason; unlock event logged; firm-side staff always see full content regardless of lock state; client-uploaded documents structurally cannot be locked (data-model enforcement — DeliverableLock entity applies only to firm-created Files); payment-status model is abstraction (manual now; ledger-sync and native payment providers reserved for P2)

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 10 — Audit + Evidence + Retention + Administration (Days 46–50) ⬅ UPDATED

**Goal:** Governance and administrative workflows operate as an integrated part of the MVP, the firm's subscription and billing run end-to-end, and Haawks has a working platform-governance console.

**Figma focus:** Audit, evidence, retention, team and work-group screens; trial/checkout/billing views; System Admin firm-management and feature-flag screens.

**Technology:** Spring Boot (audit service, retention service, evidence-pack service, admin service, billing service); PostgreSQL (audit events, Merkle roots, retention rules, deletion certificates, team records, work groups, tasks, subscriptions, invoices, feature flags); Kafka (audit event stream, Merkle batching); Redis (rate limits, ephemeral locks); OpenSearch (audit search index); S3 (evidence pack exports); Stripe API (Checkout + Billing); React + TypeScript (audit UI, evidence pack UI, retention dashboard, team management UI, admin console UI, billing UI); HashiCorp Vault (billing metadata, Stripe tokens).

#### TODO
- [ ] **Audit events and integrity requirements** — Immutable, timestamped audit events for all actions: file lifecycle, sharing/link access, access & identity, retention/governance, classification decisions, connector lifecycle, email workspace (metadata only), chat (metadata only), signature lifecycle, payment locks, client exchange, firm/team management, work groups/tasks, subscription events, evidence-pack generation/export; each event: actor, action, target, timestamp UTC, device/IP, outcome; failures included; secrets never logged; high-volume noise aggregated; append-only (no role can edit/delete — correction is appended event); hash-chained (each entry incorporates previous entry's digest); UTC timestamps from reliable source
- [ ] **Audit search / filter / export** — Firm Admin can view and search firm's entire audit trail; filters by actor, action, target, date range, event type; search results permission-filtered; export in CSV/XLSX; End User staff see only their own activity (logins, sessions, devices, own file actions, access analytics for links they created); System Admin restricted to metadata and governance — never file/email/chat content
- [ ] **Evidence pack generation / export** — Firm Admin self-service: "Evidence pack" from client file or firm dashboard; scope by client and/or period, optionally by category; background generation with progress indicator; pack contents: documents (or hash manifest), provenance envelopes, full audit event chain, retention history, signature evidence, deletion certificates, item digests, hash-chain/Merkle proofs with plain verification instructions, automated pass/fail integrity check report, human-readable cover sheet; formats: PDF + CSV/XLSX; export itself is an audit event; generation and export logged
- [ ] **Retention review / disposal** — Dashboard surfaces due/overdue retention reviews; opening one lists eligible documents with class and trigger; Firm Admin confirms disposal (or defers, or applies hold); confirmed disposals delete content and generate sealed deletion certificate (document identity, deletion time, governing policy, authoriser), anchored via audit sealing; legal hold at client or document level suspends disposal and deletion until lifted (logged); retention class assigned automatically at capture from taxonomy category or manually; period + trigger (e.g. "6 years from end of tax year"); client-state triggers (firm-set "client disengaged" status starts post-relationship clocks); disposal-eligible dates computed and displayed; confirm-to-dispose flow — never silent deletion
- [ ] **Team management** — Firm Admin invites staff by email with role assignment; bulk invitation (multiple email or CSV); invitation states: invited / accepted / verification pending / active; re-send or revoke pending invitations; role assignment and change enforced server-side; invitation, acceptance, role change and provisioning all recorded in audit trail
- [ ] **User status / leavers** — Firm Admin deactivates leaver immediately: sessions terminated, mailbox connection revoked, synced devices unlinked; leaver's filed documents retained under firm; ownership/stewardship of leaver's folders, files and pending items transferred to nominated member; all logged; leaver's personal account data handled separately from firm's client records; never delete leaver's client documents in breach of retention or legal hold
- [ ] **Work Groups** — Permitted user creates Work Group linked to client or engagement/work type; name, description, assigned members; each group has: group chat (E2EE), visibility of linked client file within each member's permissions, client's relevant email threads, group's task list; archiving preserves chat, tasks and history
- [ ] **Task assignment** — Create tasks within group: title, description, assignee(s), due date, priority, linked documents or checklist items; tasks may be created from document or email; status tracking: to do / in progress / waiting on client / done; "waiting on client" may link to outstanding document-request item and auto-clears on receipt; notifications on assignment, approaching due dates, overdue tasks; "my tasks" view per user across groups; Firm Admin sees per-group and per-client task overview alongside document-status view; every group and task event (create, assign, status change, complete, due-date change) recorded in audit trail
- [ ] **Stripe Checkout / Billing (monthly)** — One plan priced per firm, billed monthly in GBP via Stripe Checkout + Billing; card payments only (Visa, Mastercard, Apple Pay); PCI handling entirely by Stripe; Haawks stores only token and card metadata (type, last four, expiry) — never full number or CVV; time-limited free trial (System Admin-configurable) with clear in-product state (days remaining, what happens at expiry); upgrade to paid via Stripe Checkout; failed payments: Stripe retry defaults with email notification and grace period; lapsed firm becomes read-only; no data deleted for non-payment in breach of retention or legal hold
- [ ] **Trial state, VAT receipts, billing view** — Trial state visible in-product; VAT-compliant receipt/invoice per charge emailed to billing contact and available in billing dashboard; billing dashboard: current plan, next charge date, payment method, full invoice/payment history; Firm Admin only
- [ ] **Failed-payment handling, read-only fallback** — Stripe retry schedule with email notifications; grace period before access change; lapsed account → read-only (can view but not edit/upload/share); existing data never deleted; reactivation on payment; all billing events audit-logged
- [ ] **Per-firm price configuration** — System Admin configures per-firm pricing without code deployment; per-firm price override stored in database; price config visible to Firm Admin in billing dashboard; price changes logged
- [ ] **System Admin: firm search, suspend/reinstate** — Admin search/filter firms by profession, status, join date, region, activity; view firm status and usage metadata; suspend/deactivate with reason and notification; reinstate; permanently delete accounts subject to retention/legal hold; send direct system messages to users; all actions logged and exportable
- [ ] **System Admin: legal hold placement/lift** — Place legal hold on firm's or client's records — prevents deletion during investigation (overrides retention/disposal); lift legal hold — both actions logged; investigation view available to authorised admins only; never revealing to person under review that they are being reviewed
- [ ] **Feature flags for staged rollout** — Feature flags on all major capabilities; enable/disable features per firm; staged firm-by-firm rollout; flag changes logged in audit trail; System Admin manages flags via admin console
- [ ] **Template & legal content versioning** — Transactional email/push template management (firm-branded templates); legal content versioning (ToS, privacy, AUP, DPA); current and previously accepted versions available to Firm Admin; updated terms re-presented for acceptance on material change

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved

---

### SPRINT 11 — MVP Integration + Regression QA + Release Readiness (Days 51–55)

**Goal:** A release candidate — including the newly confirmed sharing, billing, mobile-capture, admin-console, versioning and bulk-import flows — is ready for client UAT and the next agreed release step.

**Figma focus:** Final consistency pass, UAT/release states and unresolved-state review.

**Technology:** All stack components integrated; end-to-end test automation; performance testing; security scanning; Kubernetes production deployment; monitoring dashboards (Grafana); alerting rules; backup/restore verification.

#### TODO
- [ ] **Cross-module integration** — Verify all 11 sprints connect end-to-end: signup → onboarding → connectors → capture → classification → client files → search → review → document requests → client upload → email workspace → chat → e-signature → payment locks → audit → evidence packs → retention → billing → admin; cross-module data flows tested; API contracts verified; service-to-service calls tested (gRPC + REST); Kafka event flows verified
- [ ] **Regression / end-to-end testing** — Full regression suite covering all 15 user flows (F1–F15); happy path + alternate paths + error paths for each flow; automated E2E tests (frontend + backend + database); manual exploratory testing; test results documented
- [ ] **Permission testing** — RBAC enforcement verified on every endpoint and UI action; Firm Admin can access all firm data; End User restricted to own + shared; Client restricted to explicitly shared/requested items; System Admin restricted to metadata only; permission-denied attempts logged; privilege escalation attempts tested
- [ ] **Security checks** — TLS 1.2+ enforced; encryption at rest verified; Argon2id password hashing verified; OAuth tokens encrypted at rest (HashiCorp Vault); API gateway + WAF rules tested; rate limiting on all public endpoints (client exchange, magic links, sign/upload); mTLS between internal services; PII scrubbing in logs verified; secrets not in logs verified; penetration test readiness checklist
- [ ] **Critical bug fixing** — All P1/P2 bugs from sprint demos resolved; regression bugs from integration testing fixed; performance bottlenecks addressed; error handling improved where gaps found; retry logic verified under failure conditions
- [ ] **Performance / reliability checks** — Preview and search results ~2 seconds for typical files; email workspace matches Outlook-on-the-web responsiveness; backfill, bulk import and pack generation run in background without blocking UI; durable queues verified; checksum verification on every capture; retries with backoff verified; no silent data loss; per-connector and per-file status always visible; 99.9% availability target assessed; graceful degradation tested (email workspace shows cached state with banner when Graph unavailable; capture queues and resumes)
- [ ] **Release preparation** — Production Kubernetes manifests reviewed; Terraform IaC for production environment; database migration scripts for production; backup/restore procedure tested (encrypted, geographically redundant within UK residency; defined RPO/RTO); business-continuity plan documented; firm data export on demand verified; monitoring dashboards (Grafana) populated; alerting rules configured (connector health, capture failures, error rates, storage capacity); service-status page prepared; OpenTelemetry traces and metrics flowing; Sentry error tracking active
- [ ] **UAT readiness** — Staging environment mirrors production; client testing guide prepared; UAT sign-off criteria defined (all acceptance criteria met, all critical/high bugs closed, performance targets met, security checklist complete); data migration plan for first firm; onboarding runbook; support runbook; incident response procedure; rollback plan documented

**Status gates:** Planned → In Progress → Internal QA → Staging → Client Testing → Approved → MVP COMPLETE → UAT → Production

---

## What Analytics Looks Like

Analytics and instrumentation are wired from first release in the PRD. Events are emitted for onboarding, capture, usage, client-side, and commercial activity — carrying firm ID, actor role and surface (web/app/link), with no document, email, or chat content. The System Admin has a real-time platform dashboard over these events.

However, the **55-day sprint delivery plan explicitly excludes analytics from the MVP count** — no analytics foundation, event wiring, analytics dashboards, analytics reporting, or analytics QA within the 55 working days. The 55 days are reserved for MVP functionality, UX/Figma, implementation, integrations, QA, staging, demos, client testing, fixes, approvals, and release readiness.

**Practical implication:** The event emission hooks should be built into the services during development (it's just logging structured events to Kafka), but the analytics dashboard, reporting queries, and analytics-specific QA happen post-MVP or in parallel without consuming sprint capacity.

---

## What's Explicitly Out of Scope for MVP (P2/P3)

Do NOT build these during the 55-day MVP:
- Blockchain anchoring (Polygon) — P2; audit trail ships hash-chained and Merkle-batched, anchoring-ready
- Private Vault (client-side zero-knowledge encryption) — P2
- QuickBooks, FreeAgent, Sage, TaxCalc, Gmail-as-email-workspace, SmartSearch connectors — P2
- Desktop watcher (Windows/macOS) — P2
- Staff mobile capture apps — P2
- Semantic search; Intelligent Doc (AI Q&A over documents) — P2
- Compliance-gap detection & absence-based flagging — P2
- Ledger-sync auto-unlock; native client-to-firm payments (Stripe Connect / GoCardless) — P2
- Plan tiers, seat-based pricing, Direct Debit (Bacs/SEPA), EUR billing, proration — P2
- WOPI in-browser Office editing — P2
- Client group chat — P2
- AdES/QES signatures (qualified trust service) — P3
- Legal vertical (matters, ethical walls, Clio/LEAP/DPS, court bundles) — P3
- Financial advisory vertical (suitability chains, SMCR packs, Intelliflo/Iress) — P3
- EU data residency — P3
- Calendar, mail rules, signature management in email workspace — P3
- Full practice management (capacity planning, timesheets, billing/WIP) — P3
- Public API & webhooks — P3

---

## Key Principles to Hold Throughout

1. **Single capture pipeline** — all sources flow through identical classification → client file → retention → sealing
2. **Read-only boundary is structural** — connector interface exposes no write methods; silent failure = severity-1 defect
3. **Privacy boundary is architectural** — no Haawks role reads file contents, email content, or E2EE chat content; enforced by access controls and audited
4. **No silent failures** — per-connector and per-file status always visible; everything retryable; everything logged
5. **Client Exchange is deliberately limited** — clients have no accounts, dashboards, or folder browsing; exactly the capabilities listed in Section 11.6
6. **Honest claims** — in P1, describe audit trail as "append-only, hash-chained and tamper-evident"; never claim blockchain anchoring or independence from Haawks's systems until P2
7. **E-signature is unmetered** — unlimited on every plan; built in-house; SES in P1, AdES/QES reserved for P3
8. **Payment-lock is manual-first abstraction** — designed with three provider slots (manual / ledger-sync / native) so P2 providers slot in without rework
9. **Client-uploaded documents can never be locked** — data-model enforcement, not interface preference; professional-conduct boundary
10. **Client flows completable without an app** — every client flow equally works from a magic link in any browser; app is the richer experience, link is the guaranteed fallback
