#!/usr/bin/env bash
# Relay server release packaging (M6 Task 1): cross-compile standalone
# binaries for the four bun linux targets, write dist/SHA256SUMS, and
# boot-smoke the HOST-native binary. Run from anywhere:
#   bash server/scripts/release.sh [tag]
# Tag defaults to the latest git tag (fallback 0.1.0-dev) and is only
# printed -- nothing version-shaped is baked into the binaries
# (reproducibility, M6 plan Global Constraints; compile flags per
# ADR-009 T6 deterministic-compile addendum).
set -euo pipefail

cd "$(dirname "$0")/../.."

TAG="${1:-}"
if [ -z "$TAG" ]; then
  TAG="$(git describe --tags --abbrev=0 2>/dev/null || echo "0.1.0-dev")"
fi
echo "release tag: $TAG"

TARGETS=(
  bun-linux-x64
  bun-linux-arm64
  bun-linux-x64-musl
  bun-linux-arm64-musl
)

mkdir -p dist
for target in "${TARGETS[@]}"; do
  echo "==> building dist/relay-server-$target"
  # --format=esm added (M6 Task 1, verified on Bun 1.5.0): --bytecode
  # otherwise defaults the output format to cjs, which rejects the
  # top-level await in server/src/index.ts ("await main()"). With esm
  # the full mandated deterministic flag set builds and boots.
  bun build --compile --bytecode --minify --sourcemap=linked \
    --format=esm \
    --no-compile-autoload-dotenv --no-compile-autoload-bunfig \
    --target="$target" \
    --outfile "dist/relay-server-$target" \
    server/src/index.ts
done

echo "==> writing dist/SHA256SUMS (binaries only, not .map files)"
(
  cd dist
  if command -v sha256sum >/dev/null 2>&1; then
    for target in "${TARGETS[@]}"; do
      sha256sum "relay-server-$target"
    done >SHA256SUMS
  else
    for target in "${TARGETS[@]}"; do
      shasum -a 256 "relay-server-$target"
    done >SHA256SUMS
  fi
)

# --- Boot smoke: host-native binary only -------------------------------
case "$(uname -s)" in
  Linux) ;;
  *)
    echo "boot smoke requires a Linux host (got $(uname -s))" >&2
    exit 1
    ;;
esac
case "$(uname -m)" in
  x86_64 | amd64) HOST_ARCH=x64 ;;
  aarch64 | arm64) HOST_ARCH=arm64 ;;
  *)
    echo "boot smoke: unsupported host arch $(uname -m)" >&2
    exit 1
    ;;
esac
HOST_BINARY="dist/relay-server-bun-linux-$HOST_ARCH"
[ -x "$HOST_BINARY" ] || {
  echo "boot smoke: missing host binary $HOST_BINARY" >&2
  exit 1
}

SMOKE_DIR="$(mktemp -d)"
SMOKE_PORT=18232
SMOKE_PID=""
cleanup() {
  if [ -n "$SMOKE_PID" ]; then
    kill -TERM "$SMOKE_PID" 2>/dev/null || true
  fi
  rm -rf "$SMOKE_DIR"
}
trap cleanup EXIT

echo "==> boot smoke: $HOST_BINARY (temp DB, port $SMOKE_PORT)"
PORT=$SMOKE_PORT RELAY_LAN_MODE=true RELAY_DB="$SMOKE_DIR/data.db" \
  "./$HOST_BINARY" >"$SMOKE_DIR/boot.log" 2>&1 &
SMOKE_PID=$!

health_ok=0
for _ in $(seq 1 50); do
  if ! kill -0 "$SMOKE_PID" 2>/dev/null; then
    echo "boot smoke FAILED: binary exited during boot" >&2
    cat "$SMOKE_DIR/boot.log" >&2
    exit 1
  fi
  if curl -fsS "http://127.0.0.1:$SMOKE_PORT/healthz" >/dev/null 2>&1; then
    health_ok=1
    break
  fi
  sleep 0.2
done
if [ "$health_ok" != "1" ]; then
  echo "boot smoke FAILED: /healthz not 200 within 10s" >&2
  cat "$SMOKE_DIR/boot.log" >&2
  exit 1
fi
echo "    /healthz 200"

if ! curl -fsS "http://127.0.0.1:$SMOKE_PORT/" | grep -q "SMS gateway"; then
  echo "boot smoke FAILED: GET / does not contain SMS gateway" >&2
  cat "$SMOKE_DIR/boot.log" >&2
  exit 1
fi
echo "    GET / contains SMS gateway"

APP_JS_CODE="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$SMOKE_PORT/assets/app.js")"
if [ "$APP_JS_CODE" != "404" ]; then
  echo "boot smoke FAILED: GET /assets/app.js -> $APP_JS_CODE (want 404)" >&2
  cat "$SMOKE_DIR/boot.log" >&2
  exit 1
fi
echo "    GET /assets/app.js 404"

# SIGTERM must exit 0 (timeout guard: 5s, then FAIL rather than hang).
kill -TERM "$SMOKE_PID"
for _ in $(seq 1 50); do
  kill -0 "$SMOKE_PID" 2>/dev/null || break
  sleep 0.1
done
if kill -0 "$SMOKE_PID" 2>/dev/null; then
  echo "boot smoke FAILED: binary did not exit within 5s of SIGTERM" >&2
  cat "$SMOKE_DIR/boot.log" >&2
  exit 1
fi
SMOKE_RC=0
wait "$SMOKE_PID" || SMOKE_RC=$?
SMOKE_PID=""
if [ "$SMOKE_RC" -ne 0 ]; then
  echo "boot smoke FAILED: SIGTERM exit code $SMOKE_RC (want 0)" >&2
  cat "$SMOKE_DIR/boot.log" >&2
  exit 1
fi
echo "    SIGTERM exit 0"
echo "boot smoke: PASS"

echo "==> sizes (tag $TAG)"
printf '%-34s %12s  %s\n' "TARGET" "BYTES" "HUMAN"
for target in "${TARGETS[@]}"; do
  f="dist/relay-server-$target"
  bytes="$(wc -c <"$f" | tr -d ' ')"
  human="$(ls -lh "$f" | awk '{print $5}')"
  printf '%-34s %12s  %s\n' "relay-server-$target" "$bytes" "$human"
done
echo "SHA256SUMS: dist/SHA256SUMS"
