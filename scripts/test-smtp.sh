#!/bin/bash
# SMTP connectivity test — run this from the project root.
# Reads credentials from .env (already configured).

set -euo pipefail

# Source .env (skip lines that aren't simple KEY=VALUE)
set -a
source .env 2>/dev/null || true
set +a

HOST="${SMTP_HOST:-${EMAIL_HOST:-}}"
PORT="${SMTP_PORT:-${EMAIL_PORT:-465}}"
USER="${SMTP_USERNAME:-${EMAIL_USER:-}}"
PASS="${SMTP_PASSWORD:-${EMAIL_PASSWORD:-}}"

if [[ -z "$HOST" || -z "$USER" || -z "$PASS" ]]; then
  echo "FAIL: SMTP_HOST / SMTP_USERNAME / SMTP_PASSWORD not set in .env"
  exit 1
fi

python3 - "$HOST" "$PORT" "$USER" "$PASS" << 'PYEOF'
import smtplib, ssl, sys

host, port, user, password = sys.argv[1], int(sys.argv[2]), sys.argv[3], sys.argv[4]
context = ssl.create_default_context()
try:
    with smtplib.SMTP_SSL(host, port, context=context, timeout=10) as server:
        server.ehlo()
        server.login(user, password)
        print(f"OK: SMTP auth succeeded — {user}@{host}:{port}")
except Exception as e:
    print(f"FAIL: {type(e).__name__}: {e}")
    sys.exit(1)
PYEOF
