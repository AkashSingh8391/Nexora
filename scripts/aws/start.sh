#!/usr/bin/env bash
# Haawks decloud — START: bring all Fargate services back up (desired-count 1).
# After starting, allow ~2-4 min for the Java services to cold-start
# (Spring Boot + Flyway vs the shared remote DB) before testing.
# (Same action as resume.sh — kept as an alias for the start/stop pair.)
set -euo pipefail
exec bash "$(cd "$(dirname "$0")" && pwd)/resume.sh" "$@"
