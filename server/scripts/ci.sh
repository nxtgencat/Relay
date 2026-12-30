#!/usr/bin/env bash
# CI gate for the Relay server (plan Task 1). Run from anywhere:
#   bash server/scripts/ci.sh
# Every step must pass before commit.
set -euo pipefail

cd "$(dirname "$0")/.."

bun check
bun lint
bun fmt --check
bun test

# Compile smoke: spike (a) in SPIKES.md passed, so the standalone binary
# build is part of the gate. (If that spike ever fails on a future Bun,
# skip this step WITH a comment here and a fallback note in SPIKES.md —
# never silently.)
bun build --compile --outfile /tmp/relay-smoke src/index.ts

# Boot smoke: the compiled binary must boot standalone (migrations are
# embedded via src/db/migrations-manifest.ts; $bunfs has no drizzle/
# folder). Fresh DB boot + second boot on the same DB (idempotent
# migrator) must both serve /healthz 200 and exit 0 on SIGTERM.
SMOKE_DIR="$(mktemp -d)"
SMOKE_DB="$SMOKE_DIR/data.db"
SMOKE_PORT=18231
SMOKE_PID=""

boot_binary() {
  PORT=$SMOKE_PORT RELAY_LAN_MODE=true RELAY_DB="$SMOKE_DB" \
    /tmp/relay-smoke >"$SMOKE_DIR/boot.log" 2>&1 &
  SMOKE_PID=$!
  for _ in $(seq 1 50); do
    if curl -fsS "http://127.0.0.1:$SMOKE_PORT/healthz" >/dev/null 2>&1; then
      return 0
    fi
    if ! kill -0 "$SMOKE_PID" 2>/dev/null; then
      cat "$SMOKE_DIR/boot.log"
      return 1
    fi
    sleep 0.2
  done
  cat "$SMOKE_DIR/boot.log"
  return 1
}

stop_binary() {
  kill -TERM "$SMOKE_PID"
  local rc=0
  wait "$SMOKE_PID" || rc=$?
  SMOKE_PID=""
  if [ "$rc" -ne 0 ]; then
    cat "$SMOKE_DIR/boot.log"
    return 1
  fi
}

trap 'if [ -n "$SMOKE_PID" ]; then kill -TERM "$SMOKE_PID" 2>/dev/null || true; fi; rm -rf "$SMOKE_DIR"' EXIT

boot_binary
echo "compiled binary boot 1 (fresh DB): /healthz ok"
stop_binary
boot_binary
echo "compiled binary boot 2 (existing DB, migrator no-op): /healthz ok"

# Dashboard smoke (Task 3): the single-file dashboard must serve from the
# compiled binary ($bunfs, no dashboard/ folder on disk); there are no
# separate /assets/* routes any more.
curl -fsS "http://127.0.0.1:$SMOKE_PORT/" | grep -q "SMS gateway"
echo "compiled binary dashboard: GET / contains SMS gateway"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$SMOKE_PORT/assets/app.js")" = "404" ]
echo "compiled binary dashboard: GET /assets/app.js 404"
[ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$SMOKE_PORT/docs")" = "200" ]
echo "compiled binary dashboard: GET /docs still 200"
stop_binary

# Fake-phone smoke (Task 6): full pairing -> send -> claim -> report ->
# delivered lifecycle in-process over the real HTTP handlers. Exits 0.
bun run scripts/smoke-fake-phone.ts
echo "fake-phone smoke: pairing/send/claim/report/delivered ok"

# Webhook smoke (M5 Task 4): loopback receiver + explicit drain poll proves
# signed message.sent delivery over real HTTP. Loopback only, no env gate.
bun run scripts/smoke-webhook.ts
echo "webhook smoke: signed message.sent delivery ok"
