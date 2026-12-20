#!/usr/bin/env bash
# Relay Android CI gate (M3 Task 1+): unit tests, lint, both flavor assembles,
# and the no-Google-services dependency gate (ADR-009 / R-GOOGLE-001).
set -euo pipefail

cd "$(dirname "$0")/.."

export JAVA_HOME="${JAVA_HOME:-$HOME/opt/jdk17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

# Local-network workaround (see SPIKES.md): on this machine Java's default
# IPv6 route to services.gradle.org / Maven times out; IPv4 connects fine.
case "${JAVA_TOOL_OPTIONS:-}" in
    *preferIPv4Stack*) ;;
    *) export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djava.net.preferIPv4Stack=true" ;;
esac

echo "==> Java: $($JAVA_HOME/bin/java -version 2>&1 | head -1)"
echo "==> Gradle: $(./gradlew --version --console=plain 2>/dev/null | grep -E '^Gradle ' | head -1)"

echo "==> Deprecation quarantine gate: the single deprecation suppression allowed in src/ lives only in LegacySmsFactory.kt"
deprecation_hits="$(grep -rn '@Suppress("DEPRECATION")' --include='*.kt' app/src core/src data/src telephony/src || true)"
outside_quarantine="$(printf '%s\n' "$deprecation_hits" | grep -v 'LegacySmsFactory\.kt' || true)"
if [ -n "$outside_quarantine" ]; then
    echo "DEPRECATION QUARANTINE FAILED (suppression outside LegacySmsFactory.kt):"
    printf '%s\n' "$outside_quarantine"
    exit 1
fi
if ! printf '%s\n' "$deprecation_hits" | grep -q 'LegacySmsFactory\.kt'; then
    echo "DEPRECATION QUARANTINE FAILED: expected suppression inside LegacySmsFactory.kt is missing"
    exit 1
fi
echo "    clean (only LegacySmsFactory.kt)"

echo "==> Unit tests + lint + flavor assembles"
./gradlew --console=plain testDebugUnitTest lint assembleDirectDebug assembleFdroidDebug

echo "==> GMS gate: no com.google.mlkit / com.google.android.gms / firebase in either flavor"
for flavor in direct fdroid; do
    config="${flavor}DebugRuntimeClasspath"
    out="$(mktemp)"
    ./gradlew --console=plain :app:dependencies --configuration "$config" >"$out" 2>&1
    if grep -qiE 'com\.google\.mlkit|com\.google\.android\.gms|firebase' "$out"; then
        echo "GMS GATE FAILED for :app $config:"
        grep -inE 'com\.google\.mlkit|com\.google\.android\.gms|firebase' "$out" || true
        rm -f "$out"
        exit 1
    fi
    rm -f "$out"
    echo "    $config: clean"
done

echo "==> CI green"
