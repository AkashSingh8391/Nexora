#!/usr/bin/env bash
# Nexora decloud — RESUME the Fargate tasks (desired-count 1).
# After this, allow ~2-4 min for the Java services to cold-start
# (Spring Boot + Flyway vs the shared remote DB) before testing.
set -euo pipefail
AWS="${AWS:-aws}"
CLUSTER="${CLUSTER:-nexora-dev}"
echo "== Resuming Nexora Fargate services (desired-count -> 1) =="
for s in nexora-core-app nexora-identity-service nexora-capture-service nexora-connector-service nexora-web; do
  "$AWS" ecs update-service --cluster "$CLUSTER" --service "$s" --desired-count 1 \
    >/dev/null && echo "  $s: resuming"
done
echo "Resuming. Check: $AWS ecs describe-services --cluster $CLUSTER --query 'services[].deployments[0].runningCount' --output text"
echo "Web URL: http://nexora-web-2048643067.ap-southeast-2.elb.amazonaws.com/login  (or your Cloudflare domain)"
