# Database and infrastructure

Haawks Decloud · Technical audit · 19 November 2026 · [Audit index](README.md)

**Current evidence.** Compose configuration parsed successfully. The project-specific running-service query returned no names. Database connectivity, Redis availability, migration execution and recovery were therefore unverified in this run.

| Component | What the project defines | What still needs evidence |
|---|---|---|
| PostgreSQL | Identity migrations V1, V4, V6. Core migrations V1, V2, V3, V5, V7. Both services contain audit-schema changes. | Apply the supported startup sequence to a fresh disposable database and upgrade a populated test database. Record each migration history and the resulting event count. |
| Audit data | V5 in core defines a unique tenant/sequence index. V6 in identity and V7 in core address details representation and chain re-sealing. | Verify chain ordering and integrity after upgrades and simultaneous writes. Preserve pre-upgrade evidence when comparing histories. |
| Redis | TokenService uses Redis for revocation records. OtpService uses expiring codes and send cooldowns. | Observe expiry and revocation over a real session, including service restart. |
| Supporting services | Compose lists Kafka, LocalStack, OpenSearch, Prometheus, Grafana and Jaeger alongside PostgreSQL and Redis. | Establish connectivity and feature-level use for each service required by the deployment. |

**Evidence locations.** See `docker/docker-compose.yml` and each service’s `src/main/resources/db/migration/`. The Compose result covers only that project name and Docker context.
