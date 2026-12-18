#!/usr/bin/env bash
# ============================================================
# Whole project, one command:
#   backend  - core-app :8080 + identity-service :8082
#   frontend - Vite dev server :5173
#
# Usage:  ./start-all.sh
# ============================================================
set -euo pipefail
cd "$(dirname "$0")"
bash ./start-backend.sh
echo
bash ./start-frontend.sh
echo
echo "Everything is up:"
echo "  http://localhost:5173            (web)"
echo "  http://localhost:8080/swagger-ui.html"
echo "  http://localhost:8082/swagger-ui.html"
