# Haawks Decloud

Encrypted, audit-ready cloud storage for UK accountancy practices.

## Team setup (shared environment)

All developers work against **one shared Postgres + Redis** (host `201.18.201.83`)
so demo data, firms and the audit trail are shared. The shared credentials are
**not in git** — the team lead shares the two secrets out-of-band and each dev
puts them in their **local** `<repo>/.env` (gitignored; see the file map in
step 1).

### Run it, one command (after step 1–2 setup)

| What you want                                  | Windows (double-click or terminal) | macOS / Linux           |
| ---------------------------------------------- | ---------------------------------- | ----------------------- |
| Backend only (core-app :8080 + identity :8082) | `start-backend.bat`              | `./start-backend.sh`  |
| Frontend only (Vite :5173)                     | `start-frontend.bat`             | `./start-frontend.sh` |
| **Everything**                           | `start-all.bat`                  | `./start-all.sh`      |

Each service opens in its own terminal window/tab so its logs stay visible;
Ctrl+C in a window stops just that service. The scripts read the same `.env`
files described above — no extra configuration needed.

### 0. Prerequisites

| Tool   | Version            | Notes                                                                                                                   |
| ------ | ------------------ | ----------------------------------------------------------------------------------------------------------------------- |
| JDK    | **25** (LTS) | Required by the Gradle toolchain (`jvmToolchain(25)`). JDK 21 also works for older commits but not the §15 baseline. |
| Node   | **26**       | Pinned by `clients/web/.nvmrc` (26.13.1). `nvm install && nvm use`                                                  |
| Docker | latest             | Only needed for the local P1 data layer (optional — shared remote covers Postgres/Redis)                               |

JDK 25 installs as a **user-local toolchain**: put it anywhere (e.g.
`C:\Users\<you>\.jdk\jdk25`) and point Gradle at it —
`org.gradle.java.installations.paths` in `gradle.properties` (already set for
the author's machine; adjust to your install path).

### 1. Environment files — what goes where

Every dev creates **one** `.env` at the repo root (gitignored) — that's the
only file you *need*. The others exist for overrides; the committed
`.example` files show the layout.

| File                               | Tracked?      | Do you create it?                    | What goes in it                                                                           |
| ---------------------------------- | ------------- | ------------------------------------ | ----------------------------------------------------------------------------------------- |
| `.env` (repo root)               | ❌ gitignored | **YES — one time**            | The shared-remote credentials below (both services read it)                               |
| `services/identity-service/.env` | ❌ gitignored | only if you change the identity port | `SERVER_PORT=8082` (already the default)                                                |
| `services/core-app/.env`         | ❌ gitignored | only if you change the core port     | `SERVER_PORT=8080` (already the default)                                                |
| `clients/web/.env`               | ❌ gitignored | only if proxy ports ≠ 8082/8080     | `HAAKWS_IDENTITY_PORT` / `HAAKWS_CORE_PORT` / `VITE_API_BASE_URL`                   |
| `docker/.env`                    | ❌ gitignored | only if you re-map compose ports     | P1 stack port overrides — the compose file's inline defaults already match the doc ports |
| `*.env.example`                  | ✅ tracked    | never edit                           | Templates only                                                                            |

**`<repo>/.env` — the file you create** (copy `/.env.example`, fill in):

```ini
# Shared team data layer (ask the DBA for the app and migration credentials)
DB_URL=jdbc:postgresql://201.18.201.83:5432/haawks
# Runtime account has NOBYPASSRLS; ask the DBA for its password.
DB_USER=haawks_app
DB_PASS=<haawks_app runtime password>
# Keep DDL credentials separate from runtime traffic.
FLYWAY_USER=postgres
FLYWAY_PASS=<migration credential>

REDIS_HOST=201.18.201.83
REDIS_PORT=6379
REDIS_PASSWORD=<shared Redis password>
REDIS_DB=0

# One strong random value, e.g. 40+ chars. Both services read the SAME file,
# so identity's tokens verify in core-app automatically. Never commit it.
IDENTITY_JWT_SECRET=<your own random secret>

# Optional (Sprint 3+ services use these): KAFKA_BROKERS, S3_*, OTEL_*
```

Rules that keep it painless:

- **Gitignored** — real values never enter the repo. Anyone who commits a
  `.env` with real credentials breaks the team; the committed examples
  carry placeholders only.
- **Shell vars beat `.env`** — the Gradle dotenv loader drops any `.env` key
  that is already set in the process environment, so `DB_URL=… gradlew …`
  one-offs still work without editing files.
- **Layering** — root `.env` first, then the service's own `.env` overrides
  it (that's how ports are split: 8082 identity, 8080 core).
- The web client's `.env` is read by **Vite** (`loadEnv` in
  `vite.config.ts`), not Gradle — it only affects the dev proxy.

### 2. Start the services

```powershell
# Terminal 1 — identity-service (port 8082)
$env:SERVER_PORT="8082"; .\gradlew.bat :services:identity-service:bootRun

# Terminal 2 — core-app (port 8080)
$env:SERVER_PORT="8080"; .\gradlew.bat :services:core-app:bootRun

# Terminal 3 — capture-service (port 8085; Kafka document-capture worker +
# OCR + review-queue REST facade)
$env:KAFKA_BROKERS="localhost:9094"; .\gradlew.bat :services:capture-service:bootRun --args='--spring.profiles.active=dev'
```

> **capture-service extras** (all optional — the defaults above boot a
> retrieval-only worker):
>
> - `KAFKA_BROKERS` — the broker the worker consumes
>   `haawks.documents.captured` from (the `.env` optional key; default
>   `localhost:9092`). Kafka must be running or the consumer just idles.
> - `CAPTURE_DRAIN_ENABLED=true` — the scheduled drain runner (D-017):
>   re-claims QUEUED / stale-PROCESSING jobs a crashed worker left behind
>   every `CAPTURE_DRAIN_POLL_MILLIS` (default 15s). Without it, a
>   re-queued job waits for the next `DOCUMENT_CAPTURED` redelivery.
> - `OCR_ENABLED=true` (+ `OCR_PYTHON` / `OCR_TESSERACT` pointing at your
>   venv python and tesseract binary) — the hybrid extraction step;
>   without the toolchain, OCR-requiring jobs re-queue with
>   `OCR_UNAVAILABLE` until it's available again.
> - With OCR on, a SUCCESS/PARTIAL extraction publishes
>   `haawks.documents.ocr-completed` (D-016) and the metadata →
>   classification → confidence → review-queue chain runs on the same
>   service (Kafka topics; enable `CAPTURE_CLASSIFIED_PUBLISH_ENABLED=true`
>   to also emit the classification pointer).
>
> macOS / Linux: `KAFKA_BROKERS=localhost:9094 ./gradlew :services:capture-service:bootRun --args='--spring.profiles.active=dev'`

> **First boot on a fresh database**: start **core-app first**. Its V1
> migration creates the `tenant_common` schema that identity's V4 needs;
> a simultaneous cold start can race (identity fails once, then boots fine
> on retry).
>
> The `haawks` database itself must exist — Flyway creates schemas/tables,
> not the database. One-off: `CREATE DATABASE haawks;` on the shared server
> (the team lead did this for the current instance).

Flyway migrations auto-create the `tenant_common` schema + tables.

### 2b. Test accounts (one per role, OTP-only sign-in)

The login page offers two methods: **Sign in with OTP** (email → 6-digit
code, the PRD default flow) and **Sign in with password**. The accounts
below work with **both** — no MFA, no registration step needed.

To (re)create the ready-made test firm with one activated user per role:

```bash
bash scripts/provision-test-roles.sh
```

It creates (or reuses) a single test firm and prints the credentials.
Idempotent.

Two sign-in methods (login page: **"Sign in with OTP"** or **"Sign in with password"** tabs):

| Role                           | Email                       | Password                   | What it can do                                                                                                                        |
| ------------------------------ | --------------------------- | -------------------------- | ------------------------------------------------------------------------------------------------------------------------------------- |
| FIRM_ADMIN                     | `owner@haawks.test`       | `HaawksAdmin#2026`       | Everything in the firm (`*`), owner                                                                                                 |
| STAFF                          | `staff@haawks.test`       | `HaawksStaff#2026`       | Read files/tasks, work-group read                                                                                                     |
| PARTNER                        | `partner@haawks.test`     | `HaawksPartner#2026`     | Read/write files & clients, reports                                                                                                   |
| ACCOUNTANT                     | `accountant@haawks.test`  | `HaawksAccountant#2026`  | Read/write files, read clients & reports                                                                                              |
| CLIENT                         | `client@haawks.test`      | `HaawksClient#2026`      | Read files & documents only                                                                                                           |
| READ_ONLY                      | `readonly@haawks.test`    | `HaawksReadOnly#2026`    | Read files & clients, no writes                                                                                                       |
| SYSTEM_ADMIN (Haawks platform) | `systemadmin@haawks.test` | `HaawksSystemAdmin#2026` | Platform staff role: verification, firm metadata, legal hold, feature flags — no firm file/email/chat content (PRD privacy boundary) |

  All are in one shared test firm ("Haawks Test Firm"), except the system admin
who is in the dedicated "Haawks Platform" firm. **OTP sign-in works for every
account above** — type the email, the 6-digit code is shown on screen in dev
(no real email needed). Password sign-in also works (verified 2026-11-24).

**How the code is delivered in dev:** in `dev` mode identity-service echoes
the 6-digit code back in the API response (`debugCode`), so no real email is
needed. In the web client it just appears on the "Verify Code" step, or via API:

```bash
# 1. request the code (dev echoes it back)
curl -s -X POST http://localhost:8082/api/v1/auth/login-code \
  -H 'Content-Type: application/json' -d '{"email":"owner@haawks.test"}'
# → {"expiresIn":300,"masked":"o***@haawks.test","debugCode":"123456"}

# 2. verify → token pair
curl -s -X POST http://localhost:8082/api/v1/auth/verify-code \
  -H 'Content-Type: application/json' -d '{"email":"owner@haawks.test","code":"123456"}'
```

The 6-digit code is valid 5 minutes, one per 30 s. In production (non-dev)
the code is sent to the user's inbox instead of being echoed.

The firm/tenant ids are stored in `.test-roles-state` at the repo root
(gitignored). To reset, delete that file and re-run the script.

### 3. Web client

```bash
cd clients/web
nvm use            # picks 26.13.1 from .nvmrc
npm install
npm run dev        # http://localhost:5173 — proxies /api → 8082/8080
```

The dev proxy ports come from `clients/web/.env`
(`HAAKWS_IDENTITY_PORT=8082`, `HAAKWS_CORE_PORT=8080`) via
`loadEnv()` in `vite.config.ts`.

### 4. Swagger UI

| Service          | URL                                   |
| ---------------- | ------------------------------------- |
| identity-service | http://localhost:8082/swagger-ui.html |
| core-app         | http://localhost:8080/swagger-ui.html |

## Local P1 data layer (no shared remote)

`docker/docker-compose.p1.yml` brings up the doc-pinned stack on **its own
ports** so it coexists with anything else running:

| Service        | Image                                  | Host port |
| -------------- | -------------------------------------- | --------- |
| PostgreSQL 18  | `postgres:18-alpine`                 | 5434      |
| Redis 8.10     | `redis:8.10-alpine`                  | 6381      |
| Kafka 4.3.2    | `apache/kafka:4.3.2` (KRaft)         | 9094      |
| OpenSearch 3.9 | `opensearchproject/opensearch:3.9.0` | 9201      |
| Temporal       | `temporalio/auto-setup`              | 7234      |
| LocalStack S3  | `localstack/localstack:3`            | 4566      |
| ClamAV         | `clamav/clamav:latest`               | 3310      |

```bash
docker compose -f docker/docker-compose.p1.yml up -d
```

To use it instead of the shared remote, point `.env` at
`DB_URL=jdbc:postgresql://localhost:5434/haawks` +
`REDIS_HOST=localhost REDIS_PORT=6381`.

## Version baseline (HDC-ARCH-002 v2.3 §15, 16-Nov-2026)

| Layer   | Pinned                                                           | Deviations                                                                                               |
| ------- | ---------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| Backend | JDK 25, Kotlin 2.3.21, Spring Boot 4.1.2, Gradle 9.9.1           | Flyway **13.12.2** + `flyway-database-postgresql` (Boot's managed 12.4.0 predates PG 18 support) |
| Web     | Node 26, React 19.3, TS 6.0.3, Vite 8.3.8, Vitest 4, ESLint 9    | —                                                                                                       |
| Data    | PG 18, Redis 8.10, Kafka 4.3.2 KRaft, OpenSearch 3.9.0, Temporal | Temporal pinned `:latest` — re-pin to `1.32.2` once published on Docker Hub                         |

## Environment Variables

Both services read these (via `application.yml` placeholders + the `.env`
loader). Defaults target the shared remote:

| Variable                          | Default                                         | Description                                                                                                                             |
| --------------------------------- | ----------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| `DB_URL`                        | `jdbc:postgresql://201.18.201.83:5432/haawks` | Postgres JDBC URL                                                                                                                       |
| `DB_USER` / `DB_PASS`         | `haawks_app` / —                             | Runtime credentials; `haawks_app` is `NOBYPASSRLS`                                                                                  |
| `FLYWAY_USER` / `FLYWAY_PASS` | DBA/migrator credentials                        | Migration-only DDL credentials; never use these for runtime queries                                                                     |
| `REDIS_HOST` / `REDIS_PORT`   | `201.18.201.83` / `6379`                    | Shared Redis                                                                                                                            |
| `REDIS_PASSWORD` / `REDIS_DB` | — / `0`                                      | Redis auth (shared Redis is auth-protected; empty default keeps local dev working)                                                      |
| `SERVER_PORT`                   | `8080` (core-app) / `8082` (identity)       | Service port                                                                                                                            |
| `IDENTITY_JWT_SECRET`           | —                                              | **Single shared JWT secret** — core-app verifies what identity signs (`identity.jwt-secret`); one value in Vault in production |

> **Trap:** a local Postgres on 5432 from another project is a classic
> mis-target — always check which `DB_URL` is actually in effect
> (`/actuator/health` + the boot log's "Database: …" line).

capture-service (Sprint 4) reads these additionally — the `.env` `Optional`
keys on line 70 cover the first, the rest have safe defaults:

| Variable                                  | Default            | Description                                                                   |
| ----------------------------------------- | ------------------ | ----------------------------------------------------------------------------- |
| `KAFKA_BROKERS`                         | `localhost:9092` | Broker the worker consumes `haawks.documents.captured` from                 |
| `CAPTURE_DRAIN_ENABLED`                 | `false`          | Scheduled drain runner (D-017): re-claim stuck QUEUED / stale-PROCESSING jobs |
| `CAPTURE_DRAIN_POLL_MILLIS`             | `15000`          | Drain tick interval                                                           |
| `OCR_ENABLED`                           | `false`          | Hybrid OCR step (needs `OCR_PYTHON` + `OCR_TESSERACT` when on)            |
| `CAPTURE_OCR_COMPLETED_PUBLISH_ENABLED` | `true`           | Emit OCR completion to start metadata extraction                              |
| `CAPTURE_METADATA_PUBLISH_ENABLED`      | `true`           | Emit metadata completion to start classification                              |
| `CAPTURE_CLASSIFIED_PUBLISH_ENABLED`    | `true`           | Emit classification to start confidence evaluation                            |
| `CAPTURE_CONF_MATCH_FLOOR`              | `0.90`           | Minimum MATCHED client confidence for automatic filing                        |
| `CAPTURE_CONF_CLASSIFY_FLOOR`           | `0.50`           | Minimum classification confidence for automatic filing                        |
| `CAPTURE_FILING_AUTO_FILE_ENABLED`      | `true`           | Enable automatic placement after all independent gates pass                   |

Automatic filing also requires a `MATCHED` client status, OCR quality at or
above `0.70`, at least 50% metadata completeness, no conflicting extracted
data, and no review flag. Any failed gate leaves the document in General
Inbox and queues it for staff review. OCR itself remains off by default and
must be enabled with `OCR_ENABLED=true` plus the OCR toolchain configuration.

## Project Structure

| Area             | Location         | Language             |
| ---------------- | ---------------- | -------------------- |
| Backend services | `services/`    | Kotlin (Spring Boot) |
| Shared libraries | `shared/`      | Kotlin               |
| Web client       | `clients/web/` | TypeScript / React   |
| Docs & runbooks  | `Docs/`        | Markdown             |
