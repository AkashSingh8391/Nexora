#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — AWS deploy, SHARED-DATA MODE.
#
# Data layer = the shared remote Postgres + Redis (via the
# haawks/dev secret, populated by provision.sh). S3 = an AWS
# bucket (Smart Drive storage). No RDS/ElastiCache.
#
# Prereq: `bash scripts/aws/provision.sh`. This script:
#   1. builds the 3 app images (2 Spring Boot + web nginx) -> ECR
#   2. registers + starts Fargate services:
#        identity-service :8082 · core-app :8080 · web :80
#     (all 3 read DB/Redis/S3 endpoints from the haawks/dev secret)
#   3. optional middleware (S4 capture pipeline, OFF by default):
#        kafka · opensearch · temporal · clamav
# ============================================================
set -euo pipefail
AWS="${AWS:-aws}"
REGION="ap-southeast-2"
export AWS_DEFAULT_REGION="$REGION"
cd "$(dirname "$0")/../.."
ACCOUNT=$($AWS sts get-caller-identity --query Account --output text)
REG="$ACCOUNT.dkr.ecr.$REGION.amazonaws.com"
CLUSTER=haawks-dev
# On an existing stack retain the live task settings, staged DB references and ALB bindings.
if [[ "${1:-}" == "--redeploy" ]]; then
  shift
  exec bash scripts/aws/redeploy.sh "$@"
fi
VPC="vpc-0e266a8b310262ce4"
BUCKET=$(cat /tmp/haawks-s3-bucket 2>/dev/null || echo "")
[ -n "$BUCKET" ] || { echo "no S3 bucket — run provision.sh first"; exit 1; }
SECRET_ARN="arn:aws:secretsmanager:$REGION:$ACCOUNT:secret:haawks/dev"
TASK_ROLE="arn:aws:iam::$ACCOUNT:role/haawks-task-role"
EXEC_ROLE="arn:aws:iam::$ACCOUNT:role/service-ecs-role"

log(){ printf '\n\033[1;34m== %s ==\033[0m\n' "$*"; }

# ── 1. Build + push app images ──
log "Building app jars (Gradle)"
./gradlew :services:core-app:bootJar :services:identity-service:bootJar :services:capture-service:bootJar -q
# The Spring Boot *executable* jar is the one WITHOUT "-plain" in the name
# (the plain jar is the thin jar — `java -jar` on it does not start the app).
core_jar=$(ls services/core-app/build/libs/*.jar | grep -v -E 'plain|sources|javadoc|-qa[0-9]' | head -1)
ident_jar=$(ls services/identity-service/build/libs/*.jar | grep -v -E 'plain|sources|javadoc|-qa[0-9]' | head -1)
capture_jar=$(ls services/capture-service/build/libs/*.jar | grep -v -E 'plain|sources|javadoc|-qa[0-9]' | head -1)
[ -n "${core_jar:-}" ] && [ -n "${ident_jar:-}" ] && [ -n "${capture_jar:-}" ] || { echo "executable boot jars not found (run: ./gradlew bootJar)"; exit 1; }
echo "  using: $core_jar / $ident_jar / $capture_jar"

log "docker build + push (4 images)"
docker build -f docker/Dockerfile.core-app --build-arg "JAR=$core_jar" -t "$REG/core-app:latest" .
docker build -f docker/Dockerfile.identity-service --build-arg "JAR=$ident_jar" -t "$REG/identity-service:latest" .
docker build -f docker/Dockerfile.capture-service --build-arg "JAR=$capture_jar" -t "$REG/capture-service:latest" .
# Web image: nginx proxies to the ECS services via their Cloud Map DNS
# names (haawks-<svc>.haawks-dev) on their REAL backend ports. The image
# ships an envsubst template (docker/nginx/default.conf.template) with
# resolver 169.254.169.254, so nginx boots even while the Java services
# (or their DNS records) are still coming up — and the upstreams can be
# retargeted via the task's CORE_UP / IDENTITY_UP / CAPTURE_UP env without
# a rebuild.
docker build -f docker/Dockerfile.web -t "$REG/web:latest" .
# ECR auth WITHOUT docker login: the auth token is ~5.7KB (base64 of
# AWS:<jwt>) — far over Windows' 256-char credential-manager limit, so
# `docker login` fails with "The stub received bad data". Instead, write
# the token into a temp DOCKER_CONFIG (exactly what Docker persists in
# ~/.docker/config.json) and push against it.
# NOTE: get-authorization-token JSON is camelCase (authorizationData);
# parse it with node, not a snake_case --query (returns "None").
log "ECR auth + push (temp DOCKER_CONFIG)"
ECR_TOK=$($AWS ecr get-authorization-token | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{try{process.stdout.write(JSON.parse(s).authorizationData[0].authorizationToken)}catch(e){}})")
[ ${#ECR_TOK} -gt 100 ] || { echo "ECR token extraction failed (len ${#ECR_TOK})"; exit 1; }
ECR_CFG=$(mktemp -d)
printf '{"auths":{"%s":{"auth":"%s"}}}' "$REG" "$ECR_TOK" > "$ECR_CFG/config.json"
if command -v cygpath >/dev/null 2>&1; then export DOCKER_CONFIG=$(cygpath -w "$ECR_CFG"); else export DOCKER_CONFIG="$ECR_CFG"; fi
echo "  ECR auth ready (token ${#ECR_TOK} chars)"
for img in core-app identity-service web capture-service; do docker push "$REG/$img:latest" 2>&1 | grep -E "Pushed|latest|error" | head -2; echo "  pushed $img"; done

# register app task def. All DB/Redis/S3 endpoints come from the shared
# secret (haawks/dev). Flyway falls back to the datasource user (postgres),
# which the shared DB already has. S3 bucket + region passed as plain env.
register_app(){
  local name="$1" image="$2" mem="$3" cpu="$4" port="$5"
  # Container defs passed INLINE (JSON string), not via a /tmp param-file —
  # the native Windows aws CLI cannot see Git-Bash's /tmp (MSYS path divergence).
  local defs
  defs='[
  {
    "name": "'"$name"'", "image": "'"$image"'",
    "cpu": '"$cpu"', "memory": '"$mem"', "essential": true,
    "portMappings": [{"containerPort": '"$port"', "protocol": "tcp"}],
    "secrets": [
      {"name":"DB_URL","valueFrom":"'"$SECRET_ARN"':DB_URL::"},
      {"name":"DB_USER","valueFrom":"'"$SECRET_ARN"':DB_USER::"},
      {"name":"DB_PASS","valueFrom":"'"$SECRET_ARN"':DB_PASS::"},
      {"name":"JWT_SECRET","valueFrom":"'"$SECRET_ARN"':JWT_SECRET::"},
      {"name":"REDIS_HOST","valueFrom":"'"$SECRET_ARN"':REDIS_HOST::"},
      {"name":"REDIS_PORT","valueFrom":"'"$SECRET_ARN"':REDIS_PORT::"},
      {"name":"REDIS_PASSWORD","valueFrom":"'"$SECRET_ARN"':REDIS_PASSWORD::"},
      {"name":"S3_ENDPOINT","valueFrom":"'"$SECRET_ARN"':S3_ENDPOINT::"},
      {"name":"S3_BUCKET","valueFrom":"'"$SECRET_ARN"':S3_BUCKET::"}
    ],
    "environment": [
      {"name":"SERVER_PORT","value":"'"$port"'"},
      {"name":"IDENTITY_DEBUG","value":"true"}
    ],
    "healthCheck": {"command":["CMD-SHELL","wget -q -O- http://localhost:'"$port"'/actuator/health >/dev/null || exit 1"],"interval":10,"timeout":5,"retries":10,"startPeriod":90}
  }
]'
  $AWS ecs register-task-definition \
    --family "haawks-$name" --network-mode awsvpc --requires-compatibilities FARGATE \
    --cpu "$cpu" --memory "$mem" \
    --execution-role-arn "$EXEC_ROLE" --task-role-arn "$TASK_ROLE" \
    --container-definitions "$defs" >/dev/null
  echo "  haawks-$name registered"
}

register_app identity-service "$REG/identity-service:latest" 1024 512 8082
register_app core-app "$REG/core-app:latest" 1024 512 8080

# capture-service (Sprint 4): the DB/Redis/JWT secret mapping is the same
# (its JWT reads `IDENTITY_JWT_SECRET` → `identity.jwt-secret`).
# KAFKA_BROKERS is NOT in the secret and the optional Kafka middleware is
# OFF by default (see below): the @KafkaListener containers start but
# cannot reach a broker — they keep retrying in the background and the
# web context comes up fine, but spring's KafkaHealthIndicator would
# report DOWN → /actuator/health 503 and an ECS health check on it would
# crash-loop the task. Disable JUST that health indicator
# (MANAGEMENT_HEALTH_KAFKA_ENABLED, Spring Boot relaxed binding) so the
# task's own health check stays truthful (DB up = task up) while the
# Kafka lane stays inert until a broker is registered (the optional
# middleware block below). OCR + the Kafka publish gates keep their yml
# defaults (off).
# Same inline-JSON, escaped-double-quote style as the web task def below
# (a single-quoted JSON body with '"$VAR"' breaks is easier to get wrong —
# the `]'"` / `"'"` pairing has already bitten this script once).
$AWS ecs register-task-definition \
  --family "haawks-capture-service" --network-mode awsvpc --requires-compatibilities FARGATE \
  --cpu 512 --memory 1024 \
  --execution-role-arn "$EXEC_ROLE" --task-role-arn "$TASK_ROLE" \
  --container-definitions "[
    {
      \"name\": \"capture-service\", \"image\": \"$REG/capture-service:latest\",
      \"cpu\": 512, \"memory\": 1024, \"essential\": true,
      \"portMappings\": [{\"containerPort\": 8085, \"protocol\": \"tcp\"}],
      \"secrets\": [
        {\"name\":\"DB_URL\",\"valueFrom\":\"$SECRET_ARN:DB_URL::\"},
        {\"name\":\"DB_USER\",\"valueFrom\":\"$SECRET_ARN:DB_USER::\"},
        {\"name\":\"DB_PASS\",\"valueFrom\":\"$SECRET_ARN:DB_PASS::\"},
        {\"name\":\"IDENTITY_JWT_SECRET\",\"valueFrom\":\"$SECRET_ARN:JWT_SECRET::\"},
        {\"name\":\"REDIS_HOST\",\"valueFrom\":\"$SECRET_ARN:REDIS_HOST::\"},
        {\"name\":\"REDIS_PORT\",\"valueFrom\":\"$SECRET_ARN:REDIS_PORT::\"},
        {\"name\":\"REDIS_PASSWORD\",\"valueFrom\":\"$SECRET_ARN:REDIS_PASSWORD::\"}
      ],
      \"environment\": [
        {\"name\":\"CAPTURE_WEB_PORT\",\"value\":\"8085\"},
        {\"name\":\"IDENTITY_DEBUG\",\"value\":\"true\"},
        {\"name\":\"MANAGEMENT_HEALTH_KAFKA_ENABLED\",\"value\":\"false\"}
      ],
      \"logConfiguration\": {
        \"logDriver\": \"awslogs\",
        \"options\": {
          \"awslogs-group\": \"/ecs/haawks-capture-service\",
          \"awslogs-region\": \"$REGION\",
          \"awslogs-stream-prefix\": \"ecs\",
          \"awslogs-create-group\": \"true\"
        }
      },
      \"healthCheck\": {\"command\":[\"CMD-SHELL\",\"wget -q -O- http://localhost:8085/actuator/health >/dev/null || exit 1\"],\"interval\":15,\"timeout\":5,\"retries\":10,\"startPeriod\":90}
    }
  ]" >/dev/null
echo "  haawks-capture-service registered (kafka health indicator disabled — broker optional; cloudwatch logs enabled)"

# Web task def: Cloud Map DNS names, HOSTNAME ONLY (haawks-<svc>.haawks-dev).
# The ports live in the nginx template (proxy_pass http://$core_up:8080);
# baking a port into the env var makes nginx DNS-resolve "host:port" as
# one FQDN -> 502. (The Cloud Map zone is created by provision.sh; ECS
# auto-registers each task as an instance. No # comments inside the JSON —
# the CLI rejects it.)
$AWS ecs register-task-definition \
  --family "haawks-web" --network-mode awsvpc --requires-compatibilities FARGATE \
  --cpu 512 --memory 1024 \
  --execution-role-arn "$EXEC_ROLE" --task-role-arn "$TASK_ROLE" \
  --container-definitions "[
    {
      \"name\": \"web\", \"image\": \"$REG/web:latest\",
      \"cpu\": 512, \"memory\": 1024, \"essential\": true,
      \"portMappings\": [{\"containerPort\": 80, \"protocol\": \"tcp\"}],
      \"environment\": [
        {\"name\":\"CORE_UP\",\"value\":\"haawks-core-app.haawks-dev\"},
        {\"name\":\"IDENTITY_UP\",\"value\":\"haawks-identity-service.haawks-dev\"},
        {\"name\":\"CAPTURE_UP\",\"value\":\"haawks-capture-service.haawks-dev\"}
      ],
      \"healthCheck\": {\"command\":[\"CMD\",\"wget\",\"-q\",\"-O\",\"-\",\"http://localhost:80/\"],\"interval\":10,\"timeout\":5,\"retries\":10}
    }
  ]" >/dev/null
echo "  haawks-web registered"

# start a service on public subnets with its own SG (idempotent).
# Auto-repair: a service created by an OLDER deploy run without
# --launch-type FARGATE ends up as an EBS/EC2-infrastructure service and
# can NEVER run Fargate task definitions — delete + recreate it.
start_service(){
  local family="$1" port="$2"
  local svc="haawks-$family"
  local lt
  lt=$($AWS ecs describe-services --cluster "$CLUSTER" --services "$svc" \
    --query "services[0].launchType" --output text 2>/dev/null)
  if [ "$lt" = "EBS" ] || [ "$lt" = "EC2" ]; then
    echo "  $svc exists as $lt-infrastructure service — deleting + recreating as FARGATE"
    $AWS ecs delete-service --cluster "$CLUSTER" --service "$svc" --force >/dev/null 2>&1 || true
  fi
  local sg
  sg=$($AWS ec2 describe-security-groups --filters "Name=group-name,Values=$svc" \
    --query "SecurityGroups[0].GroupId" --output text 2>/dev/null || echo "")
  if [ -z "$sg" ]; then
    sg=$($AWS ec2 create-security-group --group-name "$svc" \
      --description "Haawks $family ingress (dev)" --vpc-id "$VPC" --query "GroupId" --output text)
    $AWS ec2 authorize-security-group-ingress --group-id "$sg" --protocol tcp \
      --port "$port" --cidr 0.0.0.0/0
  fi
  if ! $AWS ecs describe-services --cluster "$CLUSTER" --services "$svc" \
      --query "services[0].serviceName" --output text 2>/dev/null | grep -q "$svc"; then
    # Default-VPC subnets: all three route to the default IGW, and
    # assignPublicIp=ENABLED makes any of them work for Fargate. (The
    # map-public-on-create EC2 filter form is unreliable with the native
    # Windows CLI on Git-Bash, so take the whole default VPC's subnets.)
    local subs
    subs=$($AWS ec2 describe-subnets --filters "Name=vpc-id,Values=$VPC" \
      --query "Subnets[].SubnetId" --output json)
    $AWS ecs create-service --cluster "$CLUSTER" --service-name "$svc" \
      --task-definition "haawks-$family" --launch-type FARGATE --desired-count 1 \
      --network-configuration "awsvpcConfiguration={subnets=$subs,securityGroups=[$sg],assignPublicIp=ENABLED}" \
      >/dev/null
  fi
  # force this service onto the freshly registered task-def revision
  # (the new image) — a no-op if already on it
  $AWS ecs update-service --cluster "$CLUSTER" --service "$svc" \
    --task-definition "haawks-$family" --force-new-deployment >/dev/null 2>&1 || true
  echo "  $svc: started (port $port, launchType now FARGATE)"
}

# Fargate retrieves Secrets Manager values using the EXECUTION role —
# guarantee it can read haawks/* before starting the app services, or
# they crash-loop at task placement.
# Secret ARN separators are COLONS (secret:haawks/*), not slashes — a slash
# wildcard matches nothing and tasks fail with AccessDenied.
log "Ensuring execution role can read secrets"
$AWS iam list-role-policies --role-name service-ecs-role --query "PolicyNames" \
  --output text 2>/dev/null | grep -q "haawks-secrets-read" \
  || $AWS iam put-role-policy --role-name service-ecs-role --policy-name haawks-secrets-read \
    --policy-document "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Resource\":\"arn:aws:secretsmanager:$REGION:$ACCOUNT:secret:haawks/*\",\"Action\":[\"secretsmanager:GetSecretValue\",\"secretsmanager:DescribeSecret\"]}]}"
echo "  service-ecs-role secrets access confirmed"

log "Starting services (data layer is the shared remote — no in-AWS PG/Redis)"
start_service identity-service 8082
start_service core-app 8080
start_service capture-service 8085
start_service web 80

log "Optional middleware (Sprint 4 capture pipeline) — OFF by default"
echo "  Uncomment + run to add Kafka/OpenSearch/Temporal/ClamAV on AWS:"
echo "    register_mw kafka 'public.ecr.aws/kafka:4.3.2' 1024 512 9094   # then point KAFKA_BROKERS at kafka.$CLUSTER:9094"

echo
log "DEPLOY DONE (shared-data mode)"
echo "Data: shared Postgres/Redis (remote) + AWS S3 $BUCKET"
echo "Find the web public IP:  $AWS ecs describe-services --cluster $CLUSTER --services haawks-web"
echo "  -> Tasks[0].attachments[0].dnsRecord.ipAddress, then open http://<that IP>/"
echo "Test sign-in: owner@haawks.test (OTP code echoes in dev) or + HaawksAdmin#2026"
