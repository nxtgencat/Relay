#!/usr/bin/env bash
# Generate the direct-flavor self-update feed JSON (stable.json) for a
# release APK. Usage:
#   bash server/scripts/gen-feed.sh <tag> <apk-path> <apk-url>
# Emits exactly one JSON object to stdout:
#   {"version_code":N,"version_name":"X.Y.Z","apk_url":"...",
#    "sha256":"<64 hex>","size_bytes":N}
# version_code: $VERSION_CODE env override wins, else parsed from the
# defaultConfig block of android/app/build.gradle.kts: primary source is
# the elvis fallback `?: <n>` on the versionCode assignment line (the
# -PversionCode property default), fallback is a plain numeric
# versionCode assignment (incl. a legacy `// versionCode = <n>` comment).
# version_name: tag stripped of its leading "v".
# apk_url must match the pinned GitHub Releases download pattern
# (M6 plan Global Constraints: https feed, github.com releases only).
set -euo pipefail

if [ "$#" -ne 3 ]; then
  echo "usage: $0 <tag> <apk-path> <apk-url>" >&2
  exit 1
fi
TAG="$1"
APK_PATH="$2"
APK_URL="$3"

VERSION_NAME="${TAG#v}"

if [ ! -f "$APK_PATH" ]; then
  echo "gen-feed: APK not found: $APK_PATH" >&2
  exit 1
fi

# URL pin: https://github.com/<owner>/<repo>/releases/download/<tag>/<file>.apk
if ! [[ "$APK_URL" =~ ^https://github\.com/[^/]+/[^/]+/releases/download/[^/]+/[^/]+\.apk$ ]]; then
  echo "gen-feed: apk-url does not match https://github.com/<owner>/<repo>/releases/download/<tag>/<file>.apk: $APK_URL" >&2
  exit 1
fi

# The <tag> segment of the download URL must equal the release tag, else the
# published feed would point at a different release than this tag claims.
URL_TAG="$(printf '%s' "$APK_URL" | sed -nE 's#^https://github\.com/[^/]+/[^/]+/releases/download/([^/]+)/[^/]+\.apk$#\1#p')"
if [ "$URL_TAG" != "$TAG" ]; then
  echo "gen-feed: apk-url tag segment '$URL_TAG' does not match tag '$TAG': $APK_URL" >&2
  exit 1
fi

# JSON-escape a raw string, printing a JSON string literal (with quotes).
# Fallback chain python3 -> bun -> jq; fail loud if none is available so we
# never emit malformed JSON (e.g. a tag containing a quote or backslash).
json_escape() {
  local value="$1"
  if command -v python3 >/dev/null 2>&1; then
    JSON_ESCAPE_INPUT="$value" python3 -c 'import json, os, sys; sys.stdout.write(json.dumps(os.environ["JSON_ESCAPE_INPUT"], ensure_ascii=False))'
  elif command -v bun >/dev/null 2>&1; then
    JSON_ESCAPE_INPUT="$value" bun -e 'process.stdout.write(JSON.stringify(process.env.JSON_ESCAPE_INPUT ?? ""))'
  elif command -v jq >/dev/null 2>&1; then
    jq -cn --arg s "$value" '$s'
  else
    echo "gen-feed: need python3, bun, or jq to JSON-escape feed values" >&2
    return 1
  fi
}

# versionCode: env override first, else parse defaultConfig in build.gradle.kts.
VERSION_CODE="${VERSION_CODE:-}"
if [ -z "$VERSION_CODE" ]; then
  ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
  GRADLE_FILE="$ROOT_DIR/android/app/build.gradle.kts"
  if [ ! -f "$GRADLE_FILE" ]; then
    echo "gen-feed: VERSION_CODE unset and build file not found: $GRADLE_FILE" >&2
    exit 1
  fi
  VERSION_CODE="$(
    {
      # Primary: `?: <n>` fallback on the versionCode assignment line, e.g.
      #   versionCode = (...findProperty("versionCode")...)?.toIntOrNull() ?: 1
      sed -n '/defaultConfig/,/}/p' "$GRADLE_FILE" \
        | grep -E 'versionCode[[:space:]]*=' \
        | sed -nE 's/.*\?:[[:space:]]*([0-9]+).*/\1/p' \
        | head -1
      # Fallback: plain numeric versionCode assignment (e.g. a legacy
      # `// versionCode = 1` comment line or a literal default).
      sed -n '/defaultConfig/,/}/p' "$GRADLE_FILE" \
        | grep -E 'versionCode[[:space:]]*=' \
        | sed -nE 's/.*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' \
        | head -1
    } | grep -E '^[0-9]+$' | head -1 || true
  )"
fi
if ! [[ "$VERSION_CODE" =~ ^[0-9]+$ ]]; then
  echo "gen-feed: could not parse a numeric versionCode (got: '$VERSION_CODE')" >&2
  exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
  SHA256="$(sha256sum "$APK_PATH" | awk '{print $1}')"
else
  SHA256="$(shasum -a 256 "$APK_PATH" | awk '{print $1}')"
fi
SIZE_BYTES="$(wc -c <"$APK_PATH" | tr -d ' ')"

if ! [[ "$SHA256" =~ ^[0-9a-f]{64}$ ]]; then
  echo "gen-feed: sha256sum output is not 64 lowercase hex chars: '$SHA256'" >&2
  exit 1
fi

VERSION_NAME_JSON="$(json_escape "$VERSION_NAME")" || exit 1
APK_URL_JSON="$(json_escape "$APK_URL")" || exit 1

printf '{"version_code":%s,"version_name":%s,"apk_url":%s,"sha256":"%s","size_bytes":%s}\n' \
  "$VERSION_CODE" "$VERSION_NAME_JSON" "$APK_URL_JSON" "$SHA256" "$SIZE_BYTES"
