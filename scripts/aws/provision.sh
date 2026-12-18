#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — AWS deploy, SHARED-DATA MODE
#
# Data layer = the team's shared remote Postgres + Redis
# (from .env.remote / .env at the repo root) — the same ones
# local dev runs against. No RDS, no ElastiCache: the deployed
# app works immediately with the existing test firm + role
# accounts (owner@/staff@/... @haawks.test).
#
# This script (idempotent, ap-southeast-2 only):
#   1. S3 bucket: private + versioned (Smart Drive storage)
#   2. Secrets Manager: haawks/dev — shared DB/Redis creds +
#      JWT secret (from .env.remote / .env) + S3 endpoints
#   3. ECR: core-app, identity-service, web
#   4. ECS cluster haawks-dev + Cloud Map namespace
#      (service-to-service DNS: core-app.haawks-dev …)
#   5. IAM: haawks-task-role (secret read + ECR pull) and
#      service-ecs-role (logs + ECR)
#
# Prereqs: aws CLI logged in (profile default), this machine's
# .env.remote + .env present (they hold the shared creds).
# Run:  bash scripts/aws/provision.sh
# ============================================================
set -euo pipefail
AWS="${AWS:-aws}"
REGION="ap-southeast-2"
VPC="vpc-0e266a8b310262ce4"   # default VPC — confirmed via recon
export AWS_DEFAULT_REGION="$REGION"
cd "$(dirname "$0")/../.."

log(){ printf '\n\033[1;34m== %s ==\033[0m\n' "$*"; }

# ── 0. Shared data-layer creds (gitignored, machine-local) ──
[ -f .env.remote ] || { echo ".env.remote missing — expected at repo root"; exit 1; }
[ -f .env ] || { echo ".env missing — expected at repo root"; exit 1; }
set -a; source ./.env.remote; set +a
set -a; source ./.env; set +a
: "${REMOTE_PG_HOST:?} ${REMOTE_PG_USER:?} ${REMOTE_PG_PASS:?} ${REMOTE_PG_DB:?} ${IDENTITY_JWT_SECRET:?}"

# ── 0b. Connectivity probe: this machine can reach the shared stack ──
log "Probe: shared remote reachability"
node -e "
const net=require('net');
const chk=(h,p)=>new Promise(r=>{const s=net.connect(p,h);s.setTimeout(4000);
 s.on('connect',()=>{s.destroy();r(true)});s.on('timeout',()=>{s.destroy();r(false)});
 s.on('error',()=>r(false));});
Promise.all([chk('$REMOTE_PG_HOST',+$REMOTE_PG_PORT),chk('$REMOTE_REDIS_HOST',+$REMOTE_REDIS_PORT)])
 .then(([pg,rd])=>{
   console.log('  postgres reachable='+pg+' | redis reachable='+rd);
   if(!pg||!rd){console.log('  NOTE: unreachable FROM THIS MACHINE. Fargate egress differs — a firewall block will surface in the task logs at deploy time.');}
   process.exit(0);});" || echo "probe skipped/failed (non-fatal)"

# ── 1. S3: Smart Drive object storage (private, versioned) ──
log "S3"
if [ -f /tmp/haawks-s3-bucket ]; then
  BUCKET=$(cat /tmp/haawks-s3-bucket)
else
  BUCKET="haawks-smart-drive-$(date +%s)"
  $AWS s3api create-bucket --bucket "$BUCKET" --region "$REGION" \
    --create-bucket-configuration LocationConstraint="$REGION"
  $AWS s3api put-bucket-versioning --bucket "$BUCKET" \
    --versioning-configuration Status=Enabled
  $AWS s3api put-public-access-block --bucket "$BUCKET" \
    --public-access-block-configuration \
    "BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true"
  echo "$BUCKET" > /tmp/haawks-s3-bucket
fi
echo "S3: $BUCKET"

# ── 2. Secrets Manager (create-or-update: put-secret-value needs the
#      secret to exist already, so create on first run, then always put) ──
log "Secrets Manager: haawks/dev (shared data layer)"
# The secret must contain EVERY key the deployed task-def revisions reference —
# Fargate refuses to place a task if any referenced secret key is missing. The
# SMTP/WASABI keys are read by the running identity + core-app task defs; the
# values come from the machine-local .env (EMAIL_* feeds the SMTP_* contract,
# identity SmtpConfig: ${EMAIL_HOST:${SMTP_HOST:}} …). Missing keys are written
# as empty strings so the task still places (feature just stays inert).
SECRET_JSON="{\"DB_URL\":\"jdbc:postgresql://$REMOTE_PG_HOST:$REMOTE_PG_PORT/$REMOTE_PG_DB\",\"DB_USER\":\"$REMOTE_PG_USER\",\"DB_PASS\":\"$REMOTE_PG_PASS\",\"JWT_SECRET\":\"$IDENTITY_JWT_SECRET\",\"REDIS_HOST\":\"$REMOTE_REDIS_HOST\",\"REDIS_PORT\":$REMOTE_REDIS_PORT,\"REDIS_PASSWORD\":\"$REMOTE_REDIS_PASS\",\"REDIS_DB\":0,\"S3_BUCKET\":\"$BUCKET\",\"S3_ENDPOINT\":\"https://s3.$REGION.amazonaws.com\",\"SMTP_HOST\":\"${EMAIL_HOST:-}\",\"SMTP_PORT\":\"${EMAIL_PORT:-}\",\"SMTP_USERNAME\":\"${EMAIL_USER:-}\",\"SMTP_PASSWORD\":\"${EMAIL_PASSWORD:-}\",\"SMTP_PROTOCOL\":\"${SMTP_PROTOCOL:-}\",\"SMTP_AUTH\":\"${SMTP_AUTH:-}\",\"SMTP_STARTTLS\":\"${SMTP_STARTTLS:-}\",\"EMAIL_FROM\":\"${EMAIL_FROM:-}\",\"EMAIL_FROM_NAME\":\"${EMAIL_FROM_NAME:-}\",\"HAAKWS_EMAIL_ENABLED\":\"${HAAKWS_EMAIL_ENABLED:-}\",\"HAAKWS_APP_BASE_URL\":\"${HAAKWS_APP_BASE_URL:-}\",\"IDENTITY_OTP_ENABLED\":\"${IDENTITY_OTP_ENABLED:-}\",\"HAAKWS_DEV_TEMP_PASSWORD_ENABLED\":\"${HAAKWS_DEV_TEMP_PASSWORD_ENABLED:-}\",\"WASABI_ACCESS_KEY\":\"${WASABI_ACCESS_KEY:-}\",\"WASABI_SECRET_KEY\":\"${WASABI_SECRET_KEY:-}\",\"WASABI_BUCKET\":\"${WASABI_BUCKET:-}\",\"WASABI_ENDPOINT\":\"${WASABI_ENDPOINT:-}\",\"WASABI_REGION\":\"${WASABI_REGION:-}\"}"
if ! $AWS secretsmanager describe-secret --secret-id haawks/dev >/dev/null 2>&1; then
  $AWS secretsmanager create-secret --name haawks/dev --description "Haawks P1 dev shared-data-layer creds + S3 endpoints" \
    --secret-string "$SECRET_JSON" >/dev/null
  echo "secret haawks/dev created"
else
  $AWS secretsmanager put-secret-value --secret-id haawks/dev --secret-string "$SECRET_JSON" >/dev/null
  echo "secret haawks/dev updated"
fi

# ── 3. ECR repositories ──
log "ECR"
for repo in core-app identity-service web capture-service connector-service; do
  $AWS ecr describe-repositories --repository-names "$repo" >/dev/null 2>&1 \
    || $AWS ecr create-repository --repository-name "$repo" >/dev/null
  echo "  $repo ready"
done

# ── 4. ECS cluster + Cloud Map namespace + IAM ──
log "ECS cluster haawks-dev + Cloud Map + IAM"
$AWS ecs list-clusters 2>/dev/null | grep -q '"haawks-dev"' \
  || $AWS ecs create-cluster --cluster-name haawks-dev >/dev/null
# Cloud Map namespace (OPTIONAL for dev — ECS built-in service DNS
# haawks-<svc>.haawks-dev already resolves inside the cluster/VPC; this
# namespace is for later cross-VPC discovery). Non-fatal under set -e:
# a failure here must never block the IAM step below.
# NOTE: CLI service is "servicediscovery"; namespace creation op is
# create-http-namespace (classic create-namespace not in this CLI build).
if ! $AWS servicediscovery list-namespaces --query "Namespaces[?Name=='haawks-dev'].Id" \
      --output text 2>/dev/null | grep -q .; then
  $AWS servicediscovery create-http-namespace --name haawks-dev --id "haawks-dev" \
    --description "Haawks dev service discovery" >/dev/null 2>&1 \
    || echo "  (cloud map namespace creation failed — non-fatal; ECS built-in DNS still works)"
fi
ACCOUNT=$($AWS sts get-caller-identity --query Account --output text)
$AWS iam list-roles 2>/dev/null | grep -q '"haawks-task-role"' || {
  $AWS iam create-role --role-name haawks-task-role \
    --assume-role-policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ecs-tasks.amazonaws.com"},"Action":"sts:AssumeRole"}]}' >/dev/null
}
# Always (re)apply: add S3 access to the Smart Drive bucket so the app uses
# the task role instead of static S3 keys (S3 scope). Idempotent.
# NOTE: policy passed INLINE (JSON string), not via file:///tmp param files —
# the aws CLI here is a native Windows binary, so it cannot read Git-Bash's
# /tmp (MSYS path divergence would make it look for /tmp as a Windows path).
TASK_POLICY='{"Version":"2012-10-17","Statement":[
  {"Effect":"Allow","Resource":"arn:aws:secretsmanager:'$REGION':'$ACCOUNT':secret:haawks/*","Action":["secretsmanager:GetSecretValue"]},
  {"Effect":"Allow","Resource":"arn:aws:ecr:'$REGION':'$ACCOUNT':repository/*","Action":["ecr:GetAuthorizationToken","ecr:BatchGetImage","ecr:BatchCheckLayerAvailability","ecr:GetDownloadUrlForLayer"]},
  {"Effect":"Allow","Resource":["arn:aws:s3:::'$BUCKET'","arn:aws:s3:::'$BUCKET'/*"],"Action":["s3:GetObject","s3:PutObject","s3:ListBucket","s3:DeleteObject","s3:AbortMultipartUpload"]}
]}'
$AWS iam put-role-policy --role-name haawks-task-role --policy-name haawks-task-policy \
  --policy-document "$TASK_POLICY"
$AWS iam list-roles 2>/dev/null | grep -q '"service-ecs-role"' || {
  $AWS iam create-role --role-name service-ecs-role \
    --assume-role-policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ecs-tasks.amazonaws.com"},"Action":"sts:AssumeRole"}]}' >/dev/null
  # Fargate pulls Secrets Manager secrets with the EXECUTION role (not the
  # task role) — without the secrets + KMS entries, app services crash-loop
  # with "service-ecs-role is not authorized to perform
  # secretsmanager:GetSecretValue / kms:Decrypt".
  EXEC_POLICY='{"Version":"2012-10-17","Statement":[
   {"Effect":"Allow","Action":["logs:CreateLogGroup","logs:CreateLogStream","logs:PutLogEvents","logs:DescribeLogStreams"],"Resource":"*"},
   {"Effect":"Allow","Action":["ecr:GetAuthorizationToken","ecr:BatchGetImage","ecr:BatchCheckLayerAvailability","ecr:GetDownloadUrlForLayer"],"Resource":"*"},
   {"Effect":"Allow","Resource":"arn:aws:secretsmanager:'$REGION':'$ACCOUNT':secret:haawks/*","Action":["secretsmanager:GetSecretValue","secretsmanager:DescribeSecret"]},
   {"Effect":"Allow","Resource":["arn:aws:kms:'$REGION':'$ACCOUNT':key/aws/secretsmanager"],"Action":["kms:Decrypt","kms:GenerateDataKey"]}]}'
  $AWS iam put-role-policy --role-name service-ecs-role --policy-name ecs-exec-policy \
    --policy-document "$EXEC_POLICY"
  sleep 3
}
echo "cluster + namespace + IAM ready"

echo
log "PROVISION DONE (shared-data mode)"
echo "Data layer: $REMOTE_PG_HOST:$REMOTE_PG_PORT/$REMOTE_PG_DB + Redis $REMOTE_REDIS_HOST:$REMOTE_REDIS_PORT (shared, unchanged)"
echo "S3:  $BUCKET  |  ECR: 3 repos  |  ECS: haawks-dev"
echo
echo "Next: bash scripts/aws/deploy.sh"
