#!/usr/bin/env bash
# ============================================================
# Haawks Decloud — start the web client, one command.
#   Vite dev server on :5173 (new terminal tab)
#   dev proxy -> identity :8082 / core-app :8080
#
# Config: clients/web/.env (read by Vite loadEnv in vite.config.ts):
#   HAAKWS_IDENTITY_PORT, HAAKWS_CORE_PORT, VITE_API_BASE_URL
#
# Node: build baseline is Node 26 (see clients/web/.nvmrc).
# With nvm, `nvm use` picks it up automatically.
#
# Usage:  ./start-frontend.sh
# Stop:   Ctrl+C in the Vite terminal.
# ============================================================
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$REPO_ROOT/clients/web"

if command -v nvm >/dev/null 2>&1; then
  nvm use 2>/dev/null || true   # .nvmrc picks 26.13.1
fi
NODE_BIN="$(command -v node || true)"
echo "Using node: $NODE_BIN"

if [ ! -d node_modules ]; then
  echo "First run — installing dependencies..."
  npm install
fi

echo "Starting Vite dev server on :5173 (new tab)..."
if command -v tmux >/dev/null 2>&1; then
  tmux new-session -d -s haawks-web "cd $REPO_ROOT/clients/web && npm run dev"
  echo "  (tmux: attach with  tmux attach -t haawks-web)"
else
  ( npm run dev >"$REPO_ROOT/web.log" 2>&1 &
    echo "  backgrounded — log in repo-root/web.log (no tmux)" )
fi

echo "Open http://localhost:5173 in your browser."
