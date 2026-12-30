#!/usr/bin/env bash
# Start a throwaway ntfy server for IntegrationTests.
# Usage: start_ntfy.sh NTFY_BINARY PORT ENV_OUT
# Writes NTFY_URL, NTFY_REQUIRED and the auth test settings to ENV_OUT (KEY=value lines).
set -euo pipefail
NTFY="$1"
PORT="$2"
OUT="$3"
DIR="$(mktemp -d)"
export NTFY_AUTH_FILE="$DIR/auth.db"
export NTFY_AUTH_DEFAULT_ACCESS=read-write

# The terms changed in the past but the deadline is far off, so users who never accepted them keep their
# access (ntfy 2.41+ reads these; older servers ignore them).
NTFY_BASE_URL="http://127.0.0.1:$PORT" \
NTFY_LISTEN_HTTP="127.0.0.1:$PORT" \
NTFY_CACHE_FILE="$DIR/cache.db" \
NTFY_ATTACHMENT_CACHE_DIR="$DIR/attachments" \
NTFY_VISITOR_REQUEST_LIMIT_EXEMPT_HOSTS="127.0.0.1" \
NTFY_ENABLE_LOGIN=true \
NTFY_TERMS_URL=https://example.com/terms \
NTFY_TERMS_LAST_UPDATED=2026-01-01T00:00:00Z \
NTFY_TERMS_ACCEPT_DEADLINE=2099-01-01T00:00:00Z \
  nohup "$NTFY" serve > "$DIR/server.log" 2>&1 &

for i in $(seq 1 30); do
  if curl -fsS "http://127.0.0.1:$PORT/v1/health" > /dev/null 2>&1; then break; fi
  sleep 1
done
curl -fsS "http://127.0.0.1:$PORT/v1/health" > /dev/null || { cat "$DIR/server.log"; exit 1; }

# The auth database is created by the server, so users come after it starts.
PASS="pw-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
NTFY_PASSWORD="$PASS" "$NTFY" user add tester > /dev/null
"$NTFY" access tester locked rw > /dev/null
"$NTFY" access everyone locked deny > /dev/null
TOKEN="$("$NTFY" token add tester | grep -o 'tk_[A-Za-z0-9]*' | head -n1)"
test -n "$TOKEN"
# A user for the terms test, who never accepted the terms.
TERMS_PASS="pw-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
NTFY_PASSWORD="$TERMS_PASS" "$NTFY" user add terms > /dev/null

# A second server whose terms deadline has passed, for the lockout test. Its user hasn't accepted the terms yet.
LATE_PORT=$((PORT + 1))
if curl -fsS "http://127.0.0.1:$LATE_PORT/v1/health" > /dev/null 2>&1; then
  echo "port $LATE_PORT already has a server; stop it first" >&2; exit 1
fi
LATE_DIR="$DIR/late"
mkdir -p "$LATE_DIR"
NTFY_AUTH_FILE="$LATE_DIR/auth.db" \
NTFY_BASE_URL="http://127.0.0.1:$LATE_PORT" \
NTFY_LISTEN_HTTP="127.0.0.1:$LATE_PORT" \
NTFY_CACHE_FILE="$LATE_DIR/cache.db" \
NTFY_VISITOR_REQUEST_LIMIT_EXEMPT_HOSTS="127.0.0.1" \
NTFY_ENABLE_LOGIN=true \
NTFY_TERMS_URL=https://example.com/terms \
NTFY_TERMS_LAST_UPDATED=2026-01-01T00:00:00Z \
NTFY_TERMS_ACCEPT_DEADLINE=2026-01-02T00:00:00Z \
  nohup "$NTFY" serve > "$LATE_DIR/server.log" 2>&1 &
for i in $(seq 1 30); do
  if curl -fsS "http://127.0.0.1:$LATE_PORT/v1/health" > /dev/null 2>&1; then break; fi
  sleep 1
done
curl -fsS "http://127.0.0.1:$LATE_PORT/v1/health" > /dev/null || { cat "$LATE_DIR/server.log"; exit 1; }
LATE_PASS="pw-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
NTFY_AUTH_FILE="$LATE_DIR/auth.db" NTFY_PASSWORD="$LATE_PASS" "$NTFY" user add late > /dev/null
LATE_ADMIN_PASS="pw-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
NTFY_AUTH_FILE="$LATE_DIR/auth.db" NTFY_PASSWORD="$LATE_ADMIN_PASS" "$NTFY" user add --role=admin lateadmin > /dev/null

cat > "$OUT" <<EOF
NTFY_URL=http://127.0.0.1:$PORT
NTFY_REQUIRED=1
NTFY_PROTECTED_TOPIC=locked
NTFY_USER=tester
NTFY_PASS=$PASS
NTFY_TOKEN=$TOKEN
NTFY_LOG=$DIR/server.log
NTFY_TERMS_USER=terms
NTFY_TERMS_PASS=$TERMS_PASS
NTFY_LATE_URL=http://127.0.0.1:$LATE_PORT
NTFY_LATE_USER=late
NTFY_LATE_PASS=$LATE_PASS
NTFY_LATE_ADMIN_USER=lateadmin
NTFY_LATE_ADMIN_PASS=$LATE_ADMIN_PASS
NTFY_LATE_LOG=$LATE_DIR/server.log
EOF
echo "ntfy up on $PORT ($DIR)"
