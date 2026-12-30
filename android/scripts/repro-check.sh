#!/usr/bin/env bash
# Reproducible-build check for the fdroid release APK (M6 Task 2,
# ADR-007: reproducible from day one).
#
# Builds :app:assembleFdroidRelease unsigned from clean TWICE and compares
# the SHA-256 of the resulting APK. Unsigned is expected here: the fdroid
# flavor has no signing config (F-Droid signs its own builds); AGP
# normalizes zip entry timestamps in unsigned APKs by default.
#
# Exit 0 if both hashes are equal, 1 otherwise. Both hashes are always
# printed; on a mismatch also compare the two APKs entry-by-entry, e.g.
#   unzip -v <apk1> | head   (timestamps / entry order are the usual cause)
set -euo pipefail

cd "$(dirname "$0")/.."

export JAVA_HOME="${JAVA_HOME:-$HOME/opt/jdk17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

# Local-network workaround (see SPIKES.md): IPv4 route timing out on Java.
case "${JAVA_TOOL_OPTIONS:-}" in
    *preferIPv4Stack*) ;;
    *) export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djava.net.preferIPv4Stack=true" ;;
esac

RELEASE_DIR="app/build/outputs/apk/fdroid/release"

apk_path() {
    # Exactly one APK is expected (app-fdroid-release-unsigned.apk).
    ls "$RELEASE_DIR"/*.apk 2>/dev/null | head -1
}

tmp_apk="$(mktemp "${TMPDIR:-/tmp}/relay-repro-first.XXXXXX.apk")"
trap 'rm -f "$tmp_apk"' EXIT

echo "==> Repro build 1/2: ./gradlew --console=plain clean assembleFdroidRelease"
./gradlew --console=plain clean assembleFdroidRelease
APK1="$(apk_path)"
if [ -z "$APK1" ] || [ ! -s "$APK1" ]; then
    echo "REPRO CHECK FAILED: no APK produced in $RELEASE_DIR after build 1" >&2
    ls -la "$RELEASE_DIR" >&2 2>/dev/null || true
    exit 1
fi
cp "$APK1" "$tmp_apk"
HASH1="$(sha256sum "$tmp_apk" | awk '{print $1}')"
echo "    build 1 APK:   $APK1"
echo "    build 1 sha256: $HASH1"

echo "==> Repro build 2/2: ./gradlew --console=plain clean assembleFdroidRelease"
./gradlew --console=plain clean assembleFdroidRelease
APK2="$(apk_path)"
if [ -z "$APK2" ] || [ ! -s "$APK2" ]; then
    echo "REPRO CHECK FAILED: no APK produced in $RELEASE_DIR after build 2" >&2
    ls -la "$RELEASE_DIR" >&2 2>/dev/null || true
    echo "    build 1 sha256: $HASH1" >&2
    exit 1
fi
HASH2="$(sha256sum "$APK2" | awk '{print $1}')"
echo "    build 2 APK:   $APK2"
echo "    build 2 sha256: $HASH2"

if [ "$HASH1" = "$HASH2" ]; then
    echo "REPRODUCIBLE: both clean fdroidRelease builds are byte-identical ($HASH1)"
    exit 0
fi

echo "NOT REPRODUCIBLE: clean fdroidRelease builds differ" >&2
echo "    build 1 sha256: $HASH1" >&2
echo "    build 2 sha256: $HASH2" >&2
exit 1
