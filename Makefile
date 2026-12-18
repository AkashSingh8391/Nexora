.PHONY: help bootstrap infra up down logs clean test lint build proto

help: ## Show this help
	@grep -E '^[a-zA-Z_-]+:.*?## .*$$' $(MAKEFILE_LIST) | sort | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-20s\033[0m %s\n", $$1, $$2}'

# ============================================================
# Environment
# ============================================================
bootstrap: ## First-time local setup (infra + migrations + deps)
	@echo "=== Starting infrastructure ==="
	docker compose -f docker/docker-compose.yml up -d postgres redis kafka opensearch minio temporal
	@echo "=== Waiting for Postgres ==="
	@docker exec haawks-postgres pg_isready -U haawks || (sleep 5 && docker exec haawks-postgres pg_isready -U haawks)
	@echo "=== Installing web client deps ==="
	cd clients/web && npm install
	@echo "=== Done. Run 'make up' to start a service ==="

infra: ## Start only the infrastructure (no app services)
	docker compose -f docker/docker-compose.yml up -d postgres redis kafka opensearch minio temporal mailhog vault

up: ## Start full dev stack (all services)
	docker compose -f docker/docker-compose.yml up

down: ## Stop dev stack
	docker compose -f docker/docker-compose.yml down

logs: ## Tail all container logs
	docker compose -f docker/docker-compose.yml logs -f

clean: ## Stop and remove all containers + volumes (destructive)
	docker compose -f docker/docker-compose.yml down -v
	@echo "All data wiped."

# ============================================================
# Building
# ============================================================
build: ## Build all services
	@echo "=== Building Java services ==="
	cd services/core-app && ./gradlew build -x test
	cd services/identity-service && ./gradlew build -x test
	cd services/capture-service && ./gradlew build -x test
	cd services/connector-service && ./gradlew build -x test
	cd services/audit-service && ./gradlew build -x test
	cd services/billing-service && ./gradlew build -x test
	cd services/retention-service && ./gradlew build -x test
	cd services/admin-service && ./gradlew build -x test
	@echo "=== Building Go services ==="
	cd desktop-sync && go build ./cmd/syncd/
	@echo "=== Building web client ==="
	cd clients/web && npm run build

# ============================================================
# Testing
# ============================================================
test: ## Run all tests
	@echo "=== Java tests ==="
	cd services/core-app && ./gradlew test
	cd services/identity-service && ./gradlew test
	cd services/capture-service && ./gradlew test
	cd services/connector-service && ./gradlew test
	cd services/audit-service && ./gradlew test
	cd services/billing-service && ./gradlew test
	cd services/retention-service && ./gradlew test
	cd services/admin-service && ./gradlew test
	@echo "=== Go tests ==="
	cd desktop-sync && go test ./...
	@echo "=== ML tests ==="
	cd ml && python -m pytest tests/
	@echo "=== Frontend tests ==="
	cd clients/web && npm run test

test-integration: ## Run integration tests (requires infra running)
	docker compose -f docker/docker-compose.yml exec -T postgres psql -U haawks -d haawks -c "SELECT 1"
	cd services/core-app && ./gradlew integrationTest

# ============================================================
# Linting
# ============================================================
lint: ## Lint all code
	@echo "=== Linting Kotlin/Java ==="
	cd services/core-app && ./gradlew ktlintCheck
	cd services/identity-service && ./gradlew ktlintCheck
	@echo "=== Linting Go ==="
	cd desktop-sync && golangci-lint run
	@echo "=== Linting Python ==="
	cd ml && ruff check src/
	@echo "=== Linting TypeScript ==="
	cd clients/web && npm run lint

# ============================================================
# Database
# ============================================================
migrate: ## Run Flyway migrations on local Postgres
	@cd services/core-app && ./gradlew flywayMigrate \
		-Dflyway.url=jdbc:postgresql://localhost:5432/haawks \
		-Dflyway.user=haawks \
		-Dflyway.password=haawks_dev

migrate-clean: ## Reset database (destructive)
	@cd services/core-app && ./gradlew flywayClean

seed: ## Seed reference data after migration
	@cd services/core-app && ./gradlew seedData \
		-Dspring.profiles.active=dev

# ============================================================
# gRPC / Protobuf
# ============================================================
proto: ## Regenerate gRPC stubs from proto definitions
	@cd proto && make all

proto-clean: ## Remove generated gRPC files
	@cd proto && make clean

# ============================================================
# Infrastructure (Terraform)
# ============================================================
tf-plan-staging: ## Terraform plan for staging
	cd infra/terraform/environments/staging && terraform plan

tf-apply-staging: ## Terraform apply for staging
	cd infra/terraform/environments/staging && terraform apply

tf-plan-prod: ## Terraform plan for production
	cd infra/terraform/environments/production && terraform plan

tf-apply-prod: ## Terraform apply for production (prompts)
	cd infra/terraform/environments/production && terraform apply

# ============================================================
# Kubernetes
# ============================================================
k8s-deploy-staging: ## Deploy to staging cluster
	kubectl apply -f infra/k8s/base/ --context haawks-staging
	kubectl apply -f infra/k8s/services/ --context haawks-staging

k8s-deploy-prod: ## Deploy to production cluster
	kubectl apply -f infra/k8s/base/ --context haawks-production
	kubectl apply -f infra/k8s/services/ --context haawks-production

k8s-logs: ## Tail logs from all pods
	kubectl logs -l app.kubernetes.io/part-of=haawks-decloud --all-containers=true -f
