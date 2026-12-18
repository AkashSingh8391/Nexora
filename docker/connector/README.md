# Local Sprint 5 connector

From the repository root, run ./gradlew :services:connector-service:bootJar using the project JDK. Initialise core-app and identity migrations first, including firm verification. Use an approved local firm with an active Firm Admin. Set IDENTITY_JWT_SECRET to the same local signing secret used by identity-service. Supply local DB_PASS, FLYWAY_USER and FLYWAY_PASS if different from the defaults.

Create docker/connector/.env once with CONNECTOR_CREDENTIAL_KEY set to 32 random bytes encoded as base64. Keep it private and stable. The file is ignored by Git. Never reuse this local key for a shared deployment.

Run docker compose -f docker/docker-compose.yml --profile connectors up -d postgres localstack connector-service. Ensure the haawks-decloud-documents bucket exists in LocalStack on port 4566 and capture-service uses the same storage. Run the web dev server with CONNECTOR_WEB_PORT=8086. The core outbox dispatcher and capture-service must be running to process uploaded documents.

For a shared deployment use the connector-service image, set CONNECTOR_UP on the web service to the connector DNS hostname, inject the shared identity secret and a persistent deployment-specific CONNECTOR_CREDENTIAL_KEY from secret storage, and mount durable storage at /data/imports. Configure DB, Flyway and Wasabi separately. Do not use the local Compose overrides there.

For the isolated HTTP integration test set HAAWKS_WEB_SMOKE=true and run ./gradlew :services:connector-service:test --rerun-tasks with Node 26 and installed clients/web dependencies. The test uses an ephemeral localhost server, H2 and fake storage.

## Provider sign-in

Use the server variables listed in services/connector-service/.env.example. Gradle bootRun reads the service .env. For Docker, inject them into the connector container through the deployment secret store or the ignored docker/connector/.env for local use. Never put secrets in Vite. Restart the connector after configuration.

Register a confidential web application for each provider. The local callback is http://localhost:5173/connections. Register the exact public HTTPS callback for other environments and set CONNECTOR_OAUTH_REDIRECT_URI accordingly. Keep the browser on the same origin throughout sign-in. Configure delegated Files.Read and offline_access for Microsoft, Drive read-only for Google, file metadata and content read for Dropbox, and the approved read scopes plus offline access for Xero. Select one Xero organisation. Provider administrator approval may be needed.

Sign-in state lasts 10 minutes in the issuing connector process. Use one replica or sticky sessions until state is shared. Keep the sealing key consistent for every process using the same database. After a restart, start any unfinished sign-in again.
