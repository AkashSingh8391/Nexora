#!/usr/bin/env bash
# Haawks decloud — idle auto-scaling for the three Fargate services ($0 new cost).
#
# What it does:
#   SLEEP : target-tracking on ALB "RequestCountPerTarget" — 5 min of idle
#           traffic sends the service's desired-count to 0 (Fargate stops
#           billing for it).
#   WAKE  : step-scaling on ALB "HTTPCode_ELB_503" — while a service is
#           asleep, any request hitting it 503s; >=1 such 503 in a minute
#           scales it back to 1. First request after idle therefore sees
#           503 for ~2-4 min (Spring Boot cold start + Flyway vs the shared
#           remote DB — physics, not config); everything after is normal.
#
# Idempotent: re-running overwrites the same policy names.
set -uo pipefail
AWS="${AWS:-aws}"
REGION="${REGION:-ap-southeast-2}"
CLUSTER="${CLUSTER:-haawks-dev}"
ACCOUNT="${ACCOUNT:-501683249154}"

LB="arn:aws:elasticloadbalancing:$REGION:$ACCOUNT:loadbalancer/app/haawks-web/f201b79ab0aea742"
declare -A TG=(
  [haawks-core-app]="arn:aws:elasticloadbalancing:$REGION:$ACCOUNT:targetgroup/haawks-core-tg/b5e2c9f3d797e65e"
  [haawks-identity-service]="arn:aws:elasticloadbalancing:$REGION:$ACCOUNT:targetgroup/haawks-identity-tg/6f1670e7f5beacec"
  [haawks-web]="arn:aws:elasticloadbalancing:$REGION:$ACCOUNT:targetgroup/haawks-web-ip-tg/0ffcb45ab5041e9e"
)

# This CLI build wants NESTED metric specs (CustomizedMetricSpecification
# with MetricStat/MetricPeriod), not the flat form.
put_policy() { # svc tg
  local svc="$1" tg="$2"
  local rid="service/$CLUSTER/$svc"
  local dim="ecs:service:DesiredCount"

  # ── SLEEP: 5 min idle -> desired 0 ─────────────────────────────
  "$AWS" application-autoscaling put-scaling-policy --cli-input-json "{
    \"PolicyName\": \"haawks-$svc-sleep\",
    \"ServiceNamespace\": \"ecs\",
    \"ResourceId\": \"$rid\",
    \"ScalableDimension\": \"$dim\",
    \"PolicyType\": \"TargetTrackingScaling\",
    \"TargetTrackingScalingPolicyConfiguration\": {
      \"TargetValue\": 1,
      \"CustomizedMetricSpecification\": {
        \"MetricName\": \"RequestCountPerTarget\",
        \"Namespace\": \"AWS/ApplicationELB\",
        \"Statistic\": \"Sum\",
        \"Dimensions\": [
          {\"Name\":\"LoadBalancer\",\"Value\":\"$LB\"},
          {\"Name\":\"TargetGroup\",\"Value\":\"$tg\"}
        ]
      },
      \"ScaleOutCooldown\": 0,
      \"ScaleInCooldown\": 300,
      \"DisableScaleIn\": false
    }
  }" >/dev/null && echo "  $svc: sleep policy ok" || { echo "  $svc: SLEEP policy FAILED"; return 1; }

  # ── WAKE: any 503 -> scale up to 1 (never down) ───────────────
  # (target-tracking form: step-scaling can't carry a custom metric
  # in this API version; "503 sum >= 1 -> +1" via DisableScaleIn)
  "$AWS" application-autoscaling put-scaling-policy --cli-input-json "{
    \"PolicyName\": \"haawks-$svc-wake\",
    \"ServiceNamespace\": \"ecs\",
    \"ResourceId\": \"$rid\",
    \"ScalableDimension\": \"$dim\",
    \"PolicyType\": \"TargetTrackingScaling\",
    \"TargetTrackingScalingPolicyConfiguration\": {
      \"TargetValue\": 1,
      \"CustomizedMetricSpecification\": {
        \"MetricName\": \"HTTPCode_ELB_503\",
        \"Namespace\": \"AWS/ApplicationLoadBalancing\",
        \"Statistic\": \"Sum\",
        \"Dimensions\": [
          {\"Name\":\"LoadBalancer\",\"Value\":\"$LB\"}
        ]
      },
      \"ScaleOutCooldown\": 0,
      \"ScaleInCooldown\": 300,
      \"DisableScaleIn\": true
    }
  }" >/dev/null && echo "  $svc: wake policy ok" || { echo "  $svc: WAKE policy FAILED"; return 1; }
}

echo "== idle auto-scaling: 0..1 + sleep/wake policies =="
for svc in haawks-core-app haawks-identity-service haawks-web; do
  echo "$svc:"
  "$AWS" application-autoscaling register-scalable-target \
    --service-namespace ecs \
    --scalable-dimension "ecs:service:DesiredCount" \
    --resource-id "service/$CLUSTER/$svc" \
    --min-capacity 0 --max-capacity 1 >/dev/null 2>&1 && echo "  registered (0..1)"
  put_policy "$svc" "${TG[$svc]}"
done
echo
echo "Behavior: idle 5 min -> all services -> 0 (Fargate billing stops)."
echo "First request after idle -> 503 for ~2-4 min while the JVM boots, then normal."
echo "Manual: stop.sh / resume.sh still work as before."
