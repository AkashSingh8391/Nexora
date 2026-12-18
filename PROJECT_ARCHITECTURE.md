# Haawks Decloud — Project Architecture

## Monorepo Layout

```
haawks-decloud/
├── .claude/                          # Claude Code project config
├── .github/                          # GitHub Actions CI/CD workflows
│   └── workflows/
│       ├── ci.yml                    # Lint → test → build on every PR
│       ├── staging-deploy.yml        # Merge to main → deploy staging
│       └── production-deploy.yml     # Tag → deploy production
├── .husky/                           # Git hooks (pre-commit, pre-push)
├── docker/                           # Shared Docker configs
│   ├── Dockerfile.base-java          # Base image: JDK 21 + common tools
│   ├── Dockerfile.base-go            # Base image: Go 1.23 + common tools
│   ├── Dockerfile.base-python        # Base image: Python 3.12 + ML deps
│   ├── Dockerfile.base-node          # Base image: Node 20 + common tools
│   ├── docker-compose.yml            # Full local stack (all services + infra)
│   └── .env.example                  # Environment variable template
├── docs/                             # Architecture, ADRs, runbooks
│   ├── architecture.md
│   ├── adr/
│   │   ├── 001-monorepo-structure.md
│   │   ├── 002-event-backbone.md
│   │   └── ...
│   ├── runbooks/
│   │   ├── local-setup.md
│   │   ├── deploy-staging.md
│   │   └── deploy-production.md
│   └── api/
│       ├── openapi.yaml              # Shared API spec
│       └── protobuf/                 # gRPC proto definitions
│           ├── file-service.proto
│           ├── capture-service.proto
│           └── identity-service.proto
├── infra/                            # Infrastructure as code
│   ├── terraform/
│   │   ├── modules/                  # Reusable TF modules
│   │   │   ├── kubernetes/
│   │   │   ├── postgres/
│   │   │   ├── s3/
│   │   │   ├── kafka/
│   │   │   └── opensearch/
│   │   ├── environments/
│   │   │   ├── staging/
│   │   │   │   ├── main.tf
│   │   │   │   ├── variables.tf
│   │   │   │   └── terraform.tfvars
│   │   │   └── production/
│   │   │       ├── main.tf
│   │   │       ├── variables.tf
│   │   │       └── terraform.tfvars
│   │   └── README.md
│   └── k8s/
│       ├── base/                     # Base namespace configs
│       │   ├── ingress-class.yaml
│       │   └── cert-manager.yaml
│       ├── services/                 # Per-service deployments
│       │   ├── core-app/
│       │   ├── identity-service/
│       │   ├── file-service/
│       │   ├── capture-service/
│       │   └── ...
│       ├── observability/            # Monitoring stack
│       │   ├── prometheus/
│       │   ├── grafana/
│       │   ├── loki/
│       │   └── opentelemetry/
│       └── cert-manager/
├── scripts/                          # Dev and ops scripts
│   ├── bootstrap.sh                  # First-time local setup
│   ├── build-all.sh                  # Build every service
│   ├── test-all.sh                   # Run all tests
│   ├── lint-all.sh                   # Lint everything
│   ├── migrate.sh                    # Run DB migrations
│   └── seed.sh                       # Seed reference data
├── services/                         # Backend microservices
│   ├── core-app/                     # Spring Boot — main application shell
│   │   ├── build.gradle.kts
│   │   ├── settings.gradle.kts
│   │   ├── gradle.properties
│   │   ├── gradlew / gradlew.bat
│   │   ├── Dockerfile
│   │   ├── src/
│   │   │   ├── main/
│   │   │   │   ├── java/com/haawks/core/
│   │   │   │   │   ├── CoreApplication.kt
│   │   │   │   │   ├── config/
│   │   │   │   │   ├── domain/
│   │   │   │   │   │   ├── common/
│   │   │   │   │   │   │   ├── Entity.kt
│   │   │   │   │   │   │   ├── AuditEvent.kt
│   │   │   │   │   │   │   └── TenantContext.kt
│   │   │   │   │   │   ├── firm/
│   │   │   │   │   │   │   ├── Firm.kt
│   │   │   │   │   │   │   ├── User.kt
│   │   │   │   │   │   │   └── Role.kt
│   │   │   │   │   │   ├── file/
│   │   │   │   │   │   │   ├── File.kt
│   │   │   │   │   │   │   ├── Folder.kt
│   │   │   │   │   │   │   ├── Version.kt
│   │   │   │   │   │   │   └── ShareLink.kt
│   │   │   │   │   │   ├── client/
│   │   │   │   │   │   │   ├── ClientParty.kt
│   │   │   │   │   │   │   └── ClientFile.kt
│   │   │   │   │   │   ├── retention/
│   │   │   │   │   │   │   ├── RetentionRule.kt
│   │   │   │   │   │   │   └── DeletionCertificate.kt
│   │   │   │   │   │   ├── billing/
│   │   │   │   │   │   │   ├── Subscription.kt
│   │   │   │   │   │   │   └── Invoice.kt
│   │   │   │   │   │   └── audit/
│   │   │   │   │   │       ├── AuditEvent.kt
│   │   │   │   │   │       └── MerkleRoot.kt
│   │   │   │   │   ├── api/
│   │   │   │   │   │   ├── dto/
│   │   │   │   │   │   │   ├── request/
│   │   │   │   │   │   │   └── response/
│   │   │   │   │   │   ├── controller/
│   │   │   │   │   │   │   ├── FirmController.kt
│   │   │   │   │   │   │   ├── ClientController.kt
│   │   │   │   │   │   │   └── FileController.kt
│   │   │   │   │   │   └── middleware/
│   │   │   │   │   │       ├── TenantResolver.kt
│   │   │   │   │   │       └── AuthInterceptor.kt
│   │   │   │   │   ├── service/
│   │   │   │   │   │   ├── FirmService.kt
│   │   │   │   │   │   ├── FileService.kt
│   │   │   │   │   │   └── AuditService.kt
│   │   │   │   │   ├── repository/
│   │   │   │   │   │   ├── FirmRepository.kt
│   │   │   │   │   │   ├── FileRepository.kt
│   │   │   │   │   │   └── AuditRepository.kt
│   │   │   │   │   └── util/
│   │   │   │   └── resources/
│   │   │   │       ├── application.yml
│   │   │   │       ├── application-dev.yml
│   │   │   │       └── application-prod.yml
│   │   │   └── test/
│   │   │       ├── java/com/haawks/core/
│   │   │       │   └── CoreApplicationTests.kt
│   │   │       └── resources/
│   │   │           └── application-test.yml
│   │   └── gradle/
│   │       └── wrapper/
│   ├── identity-service/             # Spring Boot — auth, RBAC, sessions
│   │   ├── build.gradle.kts
│   │   ├── src/main/java/com/haawks/identity/
│   │   │   ├── IdentityApplication.kt
│   │   │   ├── domain/
│   │   │   │   ├── User.kt
│   │   │   │   ├── Role.kt
│   │   │   │   ├── Session.kt
│   │   │   │   └── Permission.kt
│   │   │   ├── api/
│   │   │   │   ├── dto/
│   │   │   │   │   ├── request/
│   │   │   │   │   │   ├── LoginRequest.kt
│   │   │   │   │   │   ├── OTPVerifyRequest.kt
│   │   │   │   │   │   └── CreateUserRequest.kt
│   │   │   │   │   └── response/
│   │   │   │   │       ├── TokenResponse.kt
│   │   │   │   │       └── UserResponse.kt
│   │   │   │   ├── controller/
│   │   │   │   │   ├── AuthController.kt
│   │   │   │   │   └── UserController.kt
│   │   │   │   └── middleware/
│   │   │   │       └── JwtAuthFilter.kt
│   │   │   ├── service/
│   │   │   │   ├── AuthService.kt
│   │   │   │   ├── TokenService.kt
│   │   │   │   └── RBACService.kt
│   │   │   └── repository/
│   │   │       ├── UserRepository.kt
│   │   │       ├── RoleRepository.kt
│   │   │       └── SessionRepository.kt
│   │   └── src/main/resources/
│   │       └── application.yml
│   ├── capture-service/              # Spring Boot + Python — document processing pipeline
│   │   ├── build.gradle.kts
│   │   ├── src/main/java/com/haawks/capture/
│   │   │   ├── CaptureApplication.kt
│   │   │   ├── service/
│   │   │   │   ├── CaptureService.kt
│   │   │   │   ├── ClassificationService.kt
│   │   │   │   └── OCRService.kt
│   │   │   └── repository/
│   │   │       ├── DocumentRepository.kt
│   │   │       └── CaptureLogRepository.kt
│   │   └── ml/
│   │       ├── requirements.txt
│   │       ├── ocr/
│   │       │   ├── __init__.py
│   │       │   └── engine.py
│   │       ├── embeddings/
│   │       │   ├── __init__.py
│   │       │   └── model.py
│   │       └── classification/
│   │           ├── __init__.py
│   │           ├── model.py
│   │           └── taxonomy.py
│   ├── connector-service/            # Spring Boot + Go — external integrations
│   │   ├── build.gradle.kts
│   │   ├── src/main/java/com/haawks/connector/
│   │   │   ├── ConnectorApplication.kt
│   │   │   ├── service/
│   │   │   │   ├── ConnectorOrchestrator.kt
│   │   │   │   ├── OAuthManager.kt
│   │   │   │   └── BackfillService.kt
│   │   │   └── connector/
│   │   │       ├── base/
│   │   │       │   └── BaseConnector.kt
│   │   │       ├── m365.kt
│   │   │       ├── xero.kt
│   │   │       ├── google-drive.kt
│   │   │       └── dropbox.kt
│   │   └── transfer/                 # Go submodule for high-concurrency transfers
│   │       ├── go.mod
│   │       ├── main.go
│   │       └── transfer/
│   │           ├── client.go
│   │           ├── downloader.go
│   │           ├── uploader.go
│   │           └── dedup.go
│   ├── audit-service/                # Spring Boot — audit trail, evidence packs
│   │   ├── build.gradle.kts
│   │   ├── src/main/java/com/haawks/audit/
│   │   │   ├── AuditApplication.kt
│   │   │   ├── service/
│   │   │   │   ├── AuditService.kt
│   │   │   │   ├── MerkleChain.kt
│   │   │   │   ├── EvidencePackService.kt
│   │   │   │   └── BlockchainAnchor.kt
│   │   │   └── repository/
│   │   │       ├── AuditEventRepository.kt
│   │   │       └── MerkleRootRepository.kt
│   │   └── src/main/resources/
│   │       └── application.yml
│   ├── billing-service/              # Spring Boot — Stripe, subscriptions
│   │   ├── build.gradle.kts
│   │   ├── src/main/java/com/haawks/billing/
│   │   │   ├── BillingApplication.kt
│   │   │   ├── service/
│   │   │   │   ├── StripeService.kt
│   │   │   │   ├── SubscriptionService.kt
│   │   │   │   └── InvoiceService.kt
│   │   │   └── webhook/
│   │   │       └── StripeWebhookController.kt
│   │   └── src/main/resources/
│   │       └── application.yml
│   ├── retention-service/            # Spring Boot — retention, disposal, legal hold
│   │   ├── build.gradle.kts
│   │   ├── src/main/java/com/haawks/retention/
│   │   │   ├── RetentionApplication.kt
│   │   │   ├── service/
│   │   │   │   ├── RetentionService.kt
│   │   │   │   └── DisposalService.kt
│   │   │   └── repository/
│   │   │       ├── RetentionRuleRepository.kt
│   │   │       └── DeletionCertificateRepository.kt
│   │   └── src/main/resources/
│   │       └── application.yml
│   └── admin-service/                # Spring Boot — System Admin platform
│       ├── build.gradle.kts
│       ├── src/main/java/com/haawks/admin/
│       │   ├── AdminApplication.kt
│       │   ├── service/
│       │   │   ├── FirmManagementService.kt
│       │   │   ├── FeatureFlagService.kt
│       │   │   └── LegalHoldService.kt
│       │   └── controller/
│       │       ├── AdminFirmController.kt
│       │       └── AdminConfigController.kt
│       └── src/main/resources/
│           └── application.yml
├── clients/                           # Client applications
│   ├── web/                           # React + TypeScript — primary desktop UI
│   │   ├── package.json
│   │   ├── tsconfig.json
│   │   ├── vite.config.ts
│   │   ├── index.html
│   │   ├── Dockerfile
│   │   ├── public/
│   │   │   └── favicon.ico
│   │   └── src/
│   │       ├── main.tsx
│   │       ├── App.tsx
│   │       ├── index.css
│   │       ├── assets/
│   │       ├── components/           # Shared/reusable components
│   │       │   ├── ui/               # Button, Modal, Toast, Table, etc.
│   │       │   ├── layout/           # Sidebar, Header, Breadcrumb, Shell
│   │       │   └── form/             # Input, Select, DatePicker, FileUpload
│   │       ├── features/             # Feature modules (domain-driven)
│   │       │   ├── auth/             # Login, OTP, verification
│   │       │   ├── firms/            # Firm management, team, billing
│   │       │   ├── drive/            # Smart Drive file browser, upload, share
│   │       │   ├── clients/          # Client list, client file, document status
│   │       │   ├── capture/          # Review queue, classification, review
│   │       │   ├── connectors/       # Connector setup, status, backfill
│   │       │   ├── search/           # Global search, filters, saved searches
│   │       │   ├── email/            # Email workspace, threading, compose
│   │       │   ├── chat/             # Staff chat, client chat, notifications
│   │       │   ├── signatures/       # Signature requests, signing flow
│   │       │   ├── payment-locks/    # Lock management, unlock flow
│   │       │   ├── audit/            # Audit trail viewer, evidence packs
│   │       │   ├── retention/        # Retention dashboard, disposal review
│   │       │   ├── work-groups/      # Work groups, tasks, group chat
│   │       │   ├── document-requests/# Document requests, checklist
│   │       │   └── admin/            # System Admin console
│   │       ├── lib/                  # Core utilities (non-UI)
│   │       │   ├── api/              # API client, auth token management
│   │       │   ├── hooks/            # Custom React hooks
│   │       │   ├── stores/           # State management (Zustand/Jotai)
│   │       │   ├── utils/            # Formatters, validators, helpers
│   │       │   └── types/            # TypeScript type definitions
│   │       ├── styles/               # Global styles, theme tokens
│   │       │   ├── tokens.css        # Design tokens (colours, spacing, type)
│   │       │   ├── global.css        # Reset, base styles
│   │       │   └── themes/           # Firm branding themes
│   │       └── test/                 # Test utilities, fixtures
│   └── client-mobile/                # React Native — iOS + Android client app
│       ├── package.json
│       ├── tsconfig.json
│       ├── app.json
│       ├── Dockerfile
│       └── src/
│           ├── App.tsx
│           ├── features/
│           │   ├── onboarding/       # Firm selection, consent, install
│           │   ├── checklist/        # Document request checklist
│           │   ├── capture/          # Camera, scan, upload
│           │   ├── chat/             # Client-side chat
│           │   ├── signatures/       # Signing flow
│           │   └── notifications/    # Push notification handling
│           └── lib/
│               ├── api/
│               ├── storage/          # Secure key storage
│               └── camera/
├── desktop-sync/                      # Go — desktop sync agent (Windows / macOS)
│   ├── go.mod
│   ├── go.sum
│   ├── main.go
│   ├── Dockerfile
│   ├── cmd/
│   │   └── syncd/
│   │       └── main.go
│   ├── internal/
│   │   ├── config/
│   │   │   └── config.go
│   │   ├── watcher/                  # Folder watching
│   │   │   └── watcher.go
│   │   ├── sync/                     # Sync engine
│   │   │   ├── engine.go
│   │   │   ├── uploader.go
│   │   │   ├── downloader.go
│   │   │   └── resolver.go
│   │   ├── transfer/                 # Transfer protocols
│   │   │   ├── client.go
│   │   │   └── chunked.go
│   │   ├── crypto/                   # Envelope encryption/decryption
│   │   │   └── envelope.go
│   │   ├── db/                       # Local state DB (SQLite)
│   │   │   └── state.go
│   │   └── logging/
│   │       └── log.go
│   ├── pkg/
│   │   └── proto/                    # gRPC client stubs
│   └── configs/
│       ├── config.dev.yaml
│       └── config.prod.yaml
├── ml/                                # Python — AI workloads (OCR, classification, embeddings)
│   ├── pyproject.toml
│   ├── requirements.txt
│   ├── Dockerfile
│   ├── src/
│   │   ├── __init__.py
│   │   ├── ocr/
│   │   │   ├── __init__.py
│   │   │   ├── engine.py             # Tesseract / PaddleOCR wrapper
│   │   │   ├── preprocess.py         # Image preprocessing
│   │   │   └── postprocess.py        # Text cleaning, layout detection
│   │   ├── embeddings/
│   │   │   ├── __init__.py
│   │   │   ├── model.py              # Sentence-transformers wrapper
│   │   │   └── indexer.py            # Vector index builder
│   │   ├── classification/
│   │   │   ├── __init__.py
│   │   │   ├── model.py              # Fine-tuned classifier
│   │   │   ├── taxonomy.py           # Fixed taxonomy definitions
│   │   │   └── matcher.py            # Client/matter matching
│   │   ├── pipeline/
│   │   │   ├── __init__.py
│   │   │   ├── orchestrator.py       # Pipeline steps
│   │   │   └── enrichment.py         # Metadata extraction
│   │   └── utils/
│   │       ├── __init__.py
│   │       ├── pdf.py
│   │       └── text.py
│   └── tests/
│       ├── test_ocr.py
│       ├── test_classification.py
│       └── test_embeddings.py
├── proto/                             # Shared gRPC protobuf definitions
│   ├── file-service.proto
│   ├── capture-service.proto
│   ├── identity-service.proto
│   ├── notification-service.proto
│   └── Makefile                       # protoc build targets
├── shared/                            # Shared libraries across services
│   ├── java-shared/                   # Kotlin/Java shared modules
│   │   ├── build.gradle.kts
│   │   ├── settings.gradle.kts
│   │   └── src/main/java/com/haawks/shared/
│   │       ├── audit/
│   │       │   └── AuditEvent.kt
│   │       ├── crypto/
│   │       │   ├── EnvelopeCrypto.kt
│   │       │   └── KeyManager.kt
│   │       ├── kafka/
│   │       │   ├── EventProducer.kt
│   │       │   └── EventConsumer.kt
│   │       ├── temporal/
│   │       │   ├── WorkflowStub.kt
│   │       │   └── ActivityStub.kt
│   │       └── tenant/
│   │           └── TenantContext.kt
│   └── typescript-shared/             # Shared TS types and utilities
│       ├── package.json
│       ├── tsconfig.json
│       └── src/
│           ├── types/                 # Shared TypeScript interfaces
│           │   ├── api.ts
│           │   ├── file.ts
│           │   ├── client.ts
│           │   └── user.ts
│           └── utils/
│               ├── formatters.ts
│               └── validators.ts
├── .env.example                       # Template for all environment variables
├── .gitignore
├── docker-compose.yml                 # Full local dev stack
├── Makefile                           # Top-level build shortcuts
├── package.json                       # Root workspace (workspaces: ["clients/*"])
├── pom.xml                            # Maven parent POM (or use Gradle)
├── README.md
└── CONTRIBUTING.md
```

---

## Key Structural Decisions

### Monorepo Rationale

- **One repo, many services** — shared proto definitions, shared crypto libraries, coordinated versioning
- **Independent deployability** — each service has its own `Dockerfile` and CI/CD path; they just share a repo
- **Shared types** — `shared/` contains cross-cutting types and crypto so nothing diverges

### Layered Service Architecture (every Spring Boot service)

```
src/main/
├── java/.../
│   ├── domain/       # Entities, value objects, pure domain logic
│   ├── api/          # Controllers, DTOs, middleware (the "edges")
│   ├── service/      # Business logic (orchestration, workflows)
│   ├── repository/   # Data access (JPA repositories, queries)
│   └── config/       # Spring config, security, Kafka, Temporal wiring
└── resources/
    ├── application.yml        # Base config
    ├── application-dev.yml    # Local dev overrides
    └── application-prod.yml   # Production config
```

### Feature-First Frontend (clients/web)

- **Not page-first** — `features/` groups everything related to a capability (components, hooks, API calls, state, types) into one folder
- **Shared UI primitives in `components/ui/`** — Button, Modal, Toast, Table used across features
- **`lib/` is non-UI** — API client, state management, utilities, types that have no visual presence
- **Theme tokens in `styles/`** — colours, spacing, typography as CSS custom properties for per-firm branding

### AI/ML Isolation (ml/)

- **Never on the hot request path** — Python services called async via Kafka/Temporal; Java/Go handles all synchronous requests
- **Models run on UK-resident GPU** — separate container, never touches the web-facing network
- **Plaintext only transient in memory** — encrypted blobs decrypted → sent to ML service → results returned → memory cleared

### Client Apps Isolation (clients/)

- **Web** — React SPA served via backend-for-frontend; standard deployment
- **Mobile** — React Native shared codebase; native modules only for secure key storage (Keychain/Keystore) and camera capture
- **Neither touches the monorepo build** — they are consumed by their own CI/CD, not the backend's

---

## Local Development Setup

### Prerequisites

| Tool                     | Version | Purpose                                          |
| ------------------------ | ------- | ------------------------------------------------ |
| **Docker Desktop** | latest  | PostgreSQL, Kafka, Redis, OpenSearch, S3 (MinIO) |
| **JDK**            | 21      | All Spring Boot services                         |
| **Go**             | 1.23    | Desktop sync agent, connector transfers          |
| **Python**         | 3.12    | ML workloads                                     |
| **Node.js**        | 20      | Web client, mobile client                        |
| **Terraform**      | 1.9+    | Infrastructure                                   |
| **kubectl**        | latest  | Kubernetes                                       |
| **protoc**         | latest  | gRPC code generation                             |
| **Gradle**         | 8.x     | Wrapper included per service                     |

### First-Time Setup

```bash
# 1. Clone
git clone git@github.com:haawks/haawks-decloud.git
cd haawks-decloud

# 2. Copy environment template
cp docker/.env.example .env
# Edit .env with your local values (DB passwords, API keys, etc.)

# 3. Start infrastructure only (Postgres, Kafka, Redis, OpenSearch, MinIO)
docker compose -f docker/docker-compose.yml up -d \
  postgres kafka redis opensearch minio

# 4. Run database migrations (from core-app)
cd services/core-app
./gradlew flywayMigrate -Dflyway.configFiles=src/main/resources/flyway.conf

# 5. Start a single service (example: identity-service)
cd services/identity-service
./gradlew bootRun --args='--spring.profiles.active=dev'

# 6. In another terminal, start the web client
cd clients/web
npm install
npm run dev
```

---

## Build & Run Commands

### All services

```bash
# Build everything
make build-all

# Run all tests
make test-all

# Lint everything
make lint-all
```

### Individual service

```bash
# Java/Kotlin service
cd services/<service-name>
./gradlew bootRun --args='--spring.profiles.active=dev'

# Go service
cd desktop-sync
go run ./cmd/syncd/main.go --config configs/config.dev.yaml

# Python ML service
cd ml
python -m ocr.engine  # or however you run it

# Web client
cd clients/web
npm run dev
```

### Docker (full stack)

```bash
docker compose -f docker/docker-compose.yml up
```

### Infrastructure

```bash
cd infra/terraform/environments/staging
terraform init
terraform plan
terraform apply
```
