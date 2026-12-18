#!/usr/bin/env bash
# Haawks decloud — STATUS: one-shot view of the live stack.
# Shows: running counts, target-group health, public URL + sign-in check.
# Read-only (no changes to AWS).
set -uo pipefail
AWS="${AWS:-aws}"
CLUSTER="${CLUSTER:-haawks-dev}"
URL="${URL:-https://pizzadays.cloud}"

c(){ $AWS ecs describe-services --cluster "$CLUSTER" --services "$1" \
      --query "services[0].runningCount" --output text 2>/dev/null; }

echo "== Fargate services =="
for s in haawks-web haawks-core-app haawks-identity-service haawks-capture-service haawks-connector-service; do
  printf "  %-24s running=%s\n" "$s" "$(c "$s")"
done

echo "== target-group health (ALB) =="
for key in connector capture; do
  arn=$("$AWS" elbv2 describe-target-groups --names "haawks-$key-uat" --query 'TargetGroups[0].TargetGroupArn' --output text) || continue
  "$AWS" elbv2 describe-target-health --target-group-arn "$arn" --query 'TargetHealthDescriptions[].TargetHealth.State' --output text | sed "s/^/  $key: /"
done
"$AWS" elbv2 describe-target-health --target-group-arn \
  "arn:aws:elasticloadbalancing:ap-southeast-2:501683249154:targetgroup/haawks-core-tg/b5e2c9f3d797e65e" \
  --query "TargetHealthDescriptions[].[TargetHealth.State]" --output text 2>/dev/null \
  | sed 's/^/  core-app:      /' || true
"$AWS" elbv2 describe-target-health --target-group-arn \
  "arn:aws:elasticloadbalancing:ap-southeast-2:501683249154:targetgroup/haawks-identity-tg/6f1670e7f5beacec" \
  --query "TargetHealthDescriptions[].[TargetHealth.State]" --output text 2>/dev/null \
  | sed 's/^/  identity:      /' || true

echo "== public routes and optional login =="
for path in /login /api/v1/staff/connectors /api/v1/staff/review-queue; do
  code=$(curl -sS -o /dev/null -w '%{http_code}' -m 30 "$URL$path")
  printf '  %s: HTTP %s\n' "$path" "$code"
done
# Optional sign-in test with a private JSON request file supplied by the operator.
if [[ -n "${HAAWKS_LOGIN_JSON_FILE:-}" ]]; then
  response=$(mktemp) || exit 1
  trap 'rm -f -- "$response"' EXIT
  code=$(curl -sS -o "$response" -w "%{http_code}" -m 30 \
    -X POST "$URL/api/v1/auth/login" -H 'Content-Type: application/json' \
    --data-binary "@$HAAWKS_LOGIN_JSON_FILE")
  grep -q 'accessToken' "$response" && echo "  login: OK ($code, token issued)" || echo "  login: FAILED ($code)"
fi
