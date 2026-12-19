#!/usr/bin/env bash
# ============================================================
# Nexora decloud — REDEPLOY: build current git HEAD -> ECR ->
# rolling restart of the Fargate services.
#
#   bash scripts/aws/redeploy.sh            # all five (default)
#   bash scripts/aws/redeploy.sh core       # just core-app
#   bash scripts/aws/redeploy.sh identity   # just identity-service
#   bash scripts/aws/redeploy.sh capture    # just capture-service (Sprint 4)
#   bash scripts/aws/redeploy.sh web        # just web (nginx)
#
# Prereqs: docker daemon running + AWS CLI logged in (aws login).
# Data (shared Postgres/Redis/S3) is never touched.
# After: Java services cold-start ~2-4 min -> bash scripts/aws/status.sh
# ============================================================
set -euo pipefail
AWS="${AWS:-aws}"
REG="${REG:-501683249154.dkr.ecr.ap-southeast-2.amazonaws.com}"
CLUSTER="${CLUSTER:-nexora-dev}"
cd "$(dirname "$0")/../.."
WHAT="${1:-all}"

log(){ printf '\n\033[1;35m== %s ==\033[0m\n' "$*"; }

# executable Spring Boot fat jar = the one WITHOUT -plain/sources/javadoc
fat_jar(){ local d; d=$(ls "$1/build/libs/"*.jar 2>/dev/null | grep -v -E 'plain|sources|javadoc|-qa[0-9]' | head -1 || true); \
  [ -n "$d" ] || { echo "no fat jar in $1/build/libs"; exit 1; }; echo "$d"; }

# ECR auth via a temp DOCKER_CONFIG (the token is ~5.7KB — over the
# Windows credential-manager 256-char limit that breaks `docker login`).
ecr_auth(){
  local tok cfg
  tok=$($AWS ecr get-authorization-token | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s).authorizationData[0].authorizationToken)}catch(e){}})")
  [ ${#tok} -gt 100 ] || { echo "ECR token extraction failed"; exit 1; }
  cfg=$(mktemp -d)
  export HAAWKS_DOCKER_TMP="$cfg"
  trap 'rm -f -- "$HAAWKS_DOCKER_TMP/config.json"' EXIT
  printf '{"auths":{"%s":{"auth":"%s"}}}' "$REG" "$tok" > "$cfg/config.json"
  if command -v cygpath >/dev/null 2>&1; then export DOCKER_CONFIG=$(cygpath -w "$cfg"); else export DOCKER_CONFIG="$cfg"; fi
}

TAG="${TAG:-develop-$(git rev-parse --short=12 HEAD)}"
deploy_one(){ # svc  (name = core-app|identity-service|capture-service|connector-service|web)
  local svc="$1"
  case "$svc" in
    core-app|identity-service|capture-service|connector-service)
      log "gradle: build $svc jar"
      ./gradlew ":services:$svc:bootJar" -q
      ;;
  esac
  log "docker: build $svc"
  if [ "$svc" = "core-app" ] || [ "$svc" = "identity-service" ] || [ "$svc" = "capture-service" ] || [ "$svc" = "connector-service" ]; then
    local jar; jar=$(fat_jar "services/$svc")
    docker build -f "docker/Dockerfile.$svc" --build-arg "JAR=$jar" -t "$REG/$svc:$TAG" .
  else
    docker build -f "docker/Dockerfile.$svc" -t "$REG/$svc:$TAG" .
  fi
  log "ecr: push $svc"
  docker push "$REG/$svc:$TAG"
  local revision
  revision=$(CLUSTER="$CLUSTER" AWS="$AWS" node scripts/aws/rollout-image.cjs "$svc" "$REG/$svc:$TAG")
  $AWS ecs wait services-stable --cluster "$CLUSTER" --services "nexora-$svc"
  local active
  active=$($AWS ecs describe-services --cluster "$CLUSTER" --services "nexora-$svc" --query "services[0].deployments[?status=='PRIMARY'].taskDefinition | [0]" --output text)
  [[ "$active" == "$revision" ]] || { echo "Rollout did not retain $revision" >&2; return 1; }
}

case "$WHAT" in
  core|core-app)      ecr_auth; deploy_one core-app ;;
  identity|identity-service) ecr_auth; deploy_one identity-service ;;
  capture|capture-service) ecr_auth; deploy_one capture-service ;;
  connector|connector-service) ecr_auth; deploy_one connector-service ;;
  web)                ecr_auth; deploy_one web ;;
  all)
    ecr_auth
    deploy_one core-app
    deploy_one identity-service
    deploy_one capture-service
    deploy_one connector-service
    deploy_one web
    ;;
  *) echo "usage: $0 [all|core|identity|capture|connector|web]"; exit 1 ;;
esac

echo "Requested services reached ECS steady state."
