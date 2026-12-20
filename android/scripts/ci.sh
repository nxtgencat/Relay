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
deprecation_hits="$(grep -rn '@Suppress("DEPRECATION")' --include='*.kt' app/src core/src data/src telephony/src connection/src || true)"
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

# ---------------------------------------------------------------------------
# Instrumented emulator smoke (M3 Task 5) — OPT-IN ONLY, never a silent pass.
#
# Default CI (RELAY_EMU unset) does NOT run instrumentation and does NOT claim
# it ran: the gate above (unit+lint+assemble) is the default proof.
#
# With RELAY_EMU=1 this step requires an emulator that is ALREADY booted and
# visible to adb as an `emulator-*` device, e.g.:
#   ~/android-sdk/emulator/emulator -avd relay-m3 -no-window -no-audio \
#       -no-snapshot -gpu swiftshader_indirect &
#   adb wait-for-device; adb shell getprop sys.boot_completed   # -> 1
# If RELAY_EMU=1 but no emulator device is present, this script FAILS loudly
# (exit 1) instead of skipping — a skipped instrumented run is never success.
#
# The SMS leg cannot be triggered from inside the app (SMS_RECEIVED is a
# protected broadcast), so this script injects it via the emulator console
# before Gradle installs+runs the tests: pm clear wipes any stale DB, the
# RECEIVE_SMS grant lets the system deliver the broadcast to the manifest
# receiver — and MainActivity is launched explicitly first, because
# `pm clear` leaves the package in the STOPPED state, in which manifest
# receivers silently receive nothing (verified on the relay-m3 AVD:
# broadcast history showed no delivery until the activity was launched).
# InboundSmsSmokeTest then polls the app's own Room DB (30s)
# for the relay-smoke-body row. `adb install -r` by Gradle preserves the DB
# row the receiver already wrote.
# ---------------------------------------------------------------------------
if [ "${RELAY_EMU:-}" = "1" ]; then
    ADB="$ANDROID_HOME/platform-tools/adb"
    echo "==> Instrumented emulator smoke (RELAY_EMU=1): requiring a booted emulator on adb"
    if ! "$ADB" devices 2>/dev/null | grep -qE '^emulator-[0-9]+[[:space:]]+device$'; then
        echo "INSTRUMENTED STEP FAILED: RELAY_EMU=1 but no booted emulator device on adb."
        echo "    Boot one first (see the comment above docs/SPIKES.md), wait for"
        echo "    sys.boot_completed=1, then re-run with RELAY_EMU=1."
        "$ADB" devices || true
        exit 1
    fi

    echo "==> Assembling direct debug + androidTest APKs"
    ./gradlew --console=plain :app:assembleDirectDebug :app:assembleDirectDebugAndroidTest

    APP_APK="app/build/outputs/apk/direct/debug/app-direct-debug.apk"
    TEST_APK="app/build/outputs/apk/androidTest/direct/debug/app-direct-debug-androidTest.apk"
    for apk in "$APP_APK" "$TEST_APK"; do
        if [ ! -f "$apk" ]; then
            echo "INSTRUMENTED STEP FAILED: expected APK not found: $apk"
            exit 1
        fi
    done

    echo "==> Installing app, clearing data, granting RECEIVE_SMS, launching activity (pm clear leaves the app STOPPED)"
    "$ADB" install -r "$APP_APK"
    "$ADB" shell pm clear app.relay.sms
    "$ADB" shell pm grant app.relay.sms android.permission.RECEIVE_SMS
    "$ADB" shell am start -n app.relay.sms/.MainActivity

    echo "==> Injecting smoke SMS via emulator console"
    "$ADB" emu sms send +15551234567 "relay-smoke-body"

    echo "==> Running connectedDirectDebugAndroidTest (Room opens, real-Keystore SecretStore, inbound SMS poll)"
    ./gradlew --console=plain :app:connectedDirectDebugAndroidTest

    echo "==> CI + instrumented emulator smoke green"
else
    echo "==> Instrumented emulator smoke SKIPPED (RELAY_EMU not set to 1; not run, not a pass)"
    echo "==> CI green (unit/lint/assemble gate only)"
fi
