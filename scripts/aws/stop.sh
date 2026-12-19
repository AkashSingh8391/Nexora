#!/usr/bin/env bash
# Nexora decloud — STOP the running Fargate tasks to pause billing.
# Sets desired-count 0 on all three app services. The ALB + target groups
# remain (cheap, ~$20/mo) but serve nothing until you run resume.sh.
# Your data (shared Postgres/Redis/S3) is UNTOUCHED.
set -euo pipefail
AWS="${AWS:-aws}"
CLUSTER="${CLUSTER:-nexora-dev}"
echo "== Stopping Nexora Fargate services (desired-count -> 0) =="
for s in nexora-core-app nexora-identity-service nexora-capture-service nexora-connector-service nexora-web; do
  "$AWS" ecs update-service --cluster "$CLUSTER" --service "$s" --desired-count 0 \
    >/dev/null && echo "  $s: stopped"
done
echo "Stopped. The 3 Fargate tasks (~\$3-4/day) no longer run."
echo "ALB keeps billing (~\$20/mo) — to stop that too: delete the load balancer (loses the stable URL)."
echo "Resume: bash scripts/aws/resume.sh"
