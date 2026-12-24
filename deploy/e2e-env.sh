#!/bin/sh
# Writes deploy/e2e.env with fresh random secrets for a throwaway installation. Never use it for a real one.
set -eu
cd "$(dirname "$0")"
key() { openssl rand -base64 32; }
password="Aa1$(openssl rand -hex 12)"
umask 077
cat > e2e.env <<EOF
COMPOSE_PROJECT_NAME=taxpilot-e2e
ENV_FILE=e2e.env
WEB_PORT=${WEB_PORT:-8099}
DB_USER=taxpilot
DB_PASSWORD=$(openssl rand -hex 16)
TAXPILOT_JWT_SECRET=$(key)
TAXPILOT_ENCRYPTION_KEY=$(key)
TAXPILOT_HMAC_KEY=$(key)
TAXPILOT_ADMIN_EMAIL=admin@example.test
TAXPILOT_ADMIN_NAME=Administrator
TAXPILOT_ADMIN_PASSWORD=$password
TAXPILOT_AUTH_RATE_LIMIT=300
TRUSTED_PROXY=127.0.0.1
BACKUP_RECIPIENT=${BACKUP_RECIPIENT:-unset}
E2E_URL=http://localhost:${WEB_PORT:-8099}
E2E_ADMIN_PASSWORD=$password
EOF
