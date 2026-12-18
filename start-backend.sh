#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — start both backend services, one command.
#   core-app        :8080   (new terminal tab)
#   identity-service :8082  (started 5s later so a FRESH
#                            database migrates its V1 schema
#                            before identity's V4)
#
# Config: reads .env at the repo root, then services/<svc>/.env.
# Shell env vars set in this terminal win over .env.
#
# Usage:  ./start-backend.sh
# Stop:   Ctrl+C in each service terminal.
# ============================================================
set -euo pipefail
cd "$(dirname "$0")"

if [ ! -f .env ]; then
  echo "[warn] .env not found at repo root."
  echo "       Copy .env.example to .env and add the shared credentials,"
  echo "       or the services will fall back to local-postgres defaults."
  echo
fi

GRADLE=./gradlew   # Windows teammates use start-backend.bat instead
[ -x "$GRADLE" ] || { echo "gradlew not found/executable — run 'sh gradlew' from the repo root"; exit 1; }

port_in_use() { (echo > "/dev/tcp/localhost/$1") 2>/dev/null; }

if port_in_use 8080; then
  echo "[skip] core-app — port 8080 already in use (already running?)."
else
  echo "Starting core-app on :8080 (new tab)..."
  if command -v tmux >/dev/null 2>&1; then
    tmux new-session -d -s haawks-core "SERVER_PORT=8080 $GRADLE :services:core-app:bootRun"
    echo "  (tmux: attach with  tmux attach -t haawks-core)"
  else
    ( SERVER_PORT=8080 "$GRADLE" :services:core-app:bootRun >core-app.log 2>&1 &
      echo "  backgrounded — log in ./core-app.log (no tmux)" )
  fi
fi

if port_in_use 8082; then
  echo "[skip] identity-service — port 8082 already in use (already running?)."
else
  echo "Starting identity-service on :8082 in 5s..."
  sleep 5
  if command -v tmux >/dev/null 2>&1; then
    tmux new-session -d -s haawks-id "SERVER_PORT=8082 $GRADLE :services:identity-service:bootRun"
    echo "  (tmux: attach with  tmux attach -t haawks-id)"
  else
    ( SERVER_PORT=8082 "$GRADLE" :services:identity-service:bootRun >identity-service.log 2>&1 &
      echo "  backgrounded — log in ./identity-service.log (no tmux)" )
  fi
fi

echo
echo "Health checks:  curl localhost:8080/actuator/health · curl localhost:8082/actuator/health"
echo "Swagger:        http://localhost:8080/swagger-ui.html · http://localhost:8082/swagger-ui.html"
