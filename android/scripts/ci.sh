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

echo "==> Unit tests + lint + flavor assembles (debug + release; R8 breaks must fail CI, M6 Task 2)"
./gradlew --console=plain testDebugUnitTest :app:testDirectDebugUnitTest :app:testFdroidDebugUnitTest lint assembleDirectDebug assembleFdroidDebug :app:assembleDirectRelease :app:assembleFdroidRelease

echo "==> Self-update permission gate (M6 Task 3): REQUEST_INSTALL_PACKAGES in direct merged manifests only, never fdroid"
for variant in directDebug directRelease; do
    merged="$(find "app/build/intermediates/merged_manifests/$variant" -name AndroidManifest.xml | head -1)"
    if [ -z "$merged" ] || [ ! -f "$merged" ]; then
        echo "MANIFEST GATE FAILED: merged manifest not found for $variant"
        exit 1
    fi
    if ! grep -q 'android.permission.REQUEST_INSTALL_PACKAGES' "$merged"; then
        echo "MANIFEST GATE FAILED: $variant merged manifest lacks REQUEST_INSTALL_PACKAGES:"
        cat "$merged"
        exit 1
    fi
    echo "    $variant: REQUEST_INSTALL_PACKAGES present"
done
for variant in fdroidDebug fdroidRelease; do
    merged="$(find "app/build/intermediates/merged_manifests/$variant" -name AndroidManifest.xml | head -1)"
    if [ -z "$merged" ] || [ ! -f "$merged" ]; then
        echo "MANIFEST GATE FAILED: merged manifest not found for $variant"
        exit 1
    fi
    if grep -q 'android.permission.REQUEST_INSTALL_PACKAGES' "$merged"; then
        echo "MANIFEST GATE FAILED: $variant merged manifest must NOT contain REQUEST_INSTALL_PACKAGES:"
        grep -n 'REQUEST_INSTALL_PACKAGES' "$merged" || true
        exit 1
    fi
    echo "    $variant: REQUEST_INSTALL_PACKAGES absent"
done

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
fi

# ---------------------------------------------------------------------------
# Emulator <-> real-server e2e (M4 Task 5) — OPT-IN ONLY, never a silent pass.
#
# With RELAY_E2E=1 this step boots the HOST Relay server (bun, temp DB,
# LAN mode, fixed test admin password, RELAY_PUBLIC_URL=http://127.0.0.1:18080
# so pairing QR payloads carry the loopback server), `adb reverse`s
# tcp:18080 into the emulator, boots AVD relay-m3 if no emulator is on adb
# (M3 boot command; ~2 min to sys.boot_completed=1), installs the app,
# pm-clears (STOPPED-state lesson: relaunch MainActivity explicitly),
# grants SEND_SMS/RECEIVE_SMS/READ_PHONE_STATE/POST_NOTIFICATIONS, and runs
# ONLY RelayE2eTest with the server base + admin password as
# instrumentation args. Server (and an emulator booted by this step) are
# killed on exit, success or failure. Any boot failure exits 1 with logs —
# never a fake green. Default CI prints SKIPPED below and does not claim it.
# ---------------------------------------------------------------------------
if [ "${RELAY_E2E:-}" = "1" ]; then
    ADB="$ANDROID_HOME/platform-tools/adb"
    EMULATOR_BIN="$ANDROID_HOME/emulator/emulator"
    E2E_PORT="18080"
    E2E_ADMIN_PASSWORD="relay-e2e-admin-password"
    E2E_BASE="http://127.0.0.1:$E2E_PORT"
    REPO_ROOT="$(pwd)/.."
    E2E_DB="$(mktemp "${TMPDIR:-/tmp}/relay-e2e-db.XXXXXX")"
    rm -f "$E2E_DB"
    E2E_SERVER_LOG="$(mktemp "${TMPDIR:-/tmp}/relay-e2e-server.XXXXXX.log")"
    E2E_EMU_LOG="$(mktemp "${TMPDIR:-/tmp}/relay-e2e-emulator.XXXXXX.log")"
    E2E_SERVER_PID=""
    E2E_EMU_PID=""
    E2E_BOOTED_EMU=0

    e2e_cleanup() {
        if [ -n "$E2E_SERVER_PID" ] && kill -0 "$E2E_SERVER_PID" 2>/dev/null; then
            kill "$E2E_SERVER_PID" 2>/dev/null || true
            wait "$E2E_SERVER_PID" 2>/dev/null || true
        fi
        "$ADB" reverse --remove "tcp:$E2E_PORT" >/dev/null 2>&1 || true
        if [ "$E2E_BOOTED_EMU" = "1" ]; then
            "$ADB" emu kill >/dev/null 2>&1 || true
            if [ -n "$E2E_EMU_PID" ] && kill -0 "$E2E_EMU_PID" 2>/dev/null; then
                kill "$E2E_EMU_PID" 2>/dev/null || true
                wait "$E2E_EMU_PID" 2>/dev/null || true
            fi
        fi
        rm -f "$E2E_DB" 2>/dev/null || true
    }
    trap e2e_cleanup EXIT

    e2e_fail() {
        echo "E2E STEP FAILED: $*"
        echo "--- host server log (tail $E2E_SERVER_LOG) ---"
        tail -40 "$E2E_SERVER_LOG" 2>/dev/null || true
        echo "--- emulator log (tail $E2E_EMU_LOG) ---"
        tail -40 "$E2E_EMU_LOG" 2>/dev/null || true
        exit 1
    }

    BUN_BIN="$(command -v bun || true)"
    [ -n "$BUN_BIN" ] || e2e_fail "bun not found on PATH (needed to boot the host server)"
    command -v curl >/dev/null 2>&1 || e2e_fail "curl not found on PATH (needed for the server health wait)"
    [ -x "$EMULATOR_BIN" ] || e2e_fail "emulator binary not found or not executable: $EMULATOR_BIN"
    [ -d "$HOME/.android/avd/relay-m3.avd" ] || e2e_fail "AVD relay-m3 not found under ~/.android/avd (see docs/SPIKES.md emulator note)"

    echo "==> Booting host Relay server on $E2E_BASE (temp DB, LAN mode)"
    pushd "$REPO_ROOT" >/dev/null
    PORT="$E2E_PORT" HOST="127.0.0.1" RELAY_DB="$E2E_DB" RELAY_LAN_MODE=true \
        RELAY_ADMIN_PASSWORD="$E2E_ADMIN_PASSWORD" RELAY_PUBLIC_URL="$E2E_BASE" \
        "$BUN_BIN" run server/src/index.ts >"$E2E_SERVER_LOG" 2>&1 &
    E2E_SERVER_PID=$!
    popd >/dev/null

    server_ok=0
    for _ in $(seq 1 60); do
        if ! kill -0 "$E2E_SERVER_PID" 2>/dev/null; then
            e2e_fail "host server exited during boot"
        fi
        if curl -fsS "$E2E_BASE/healthz" >/dev/null 2>&1; then
            server_ok=1
            break
        fi
        sleep 1
    done
    [ "$server_ok" = "1" ] || e2e_fail "host server did not answer $E2E_BASE/healthz within 60s"

    if "$ADB" devices 2>/dev/null | grep -qE '^emulator-[0-9]+[[:space:]]+device$'; then
        echo "==> Reusing already-booted emulator on adb"
    else
        echo "==> Booting emulator relay-m3 headless (no-window/no-audio/no-snapshot, swiftshader)"
        "$EMULATOR_BIN" -avd relay-m3 -no-window -no-audio -no-snapshot \
            -gpu swiftshader_indirect >"$E2E_EMU_LOG" 2>&1 &
        E2E_EMU_PID=$!
        E2E_BOOTED_EMU=1
        "$ADB" wait-for-device || e2e_fail "adb wait-for-device failed"
        boot_ok=0
        for _ in $(seq 1 60); do
            if ! kill -0 "$E2E_EMU_PID" 2>/dev/null; then
                e2e_fail "emulator exited during boot"
            fi
            completed="$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
            if [ "$completed" = "1" ]; then
                boot_ok=1
                break
            fi
            sleep 5
        done
        [ "$boot_ok" = "1" ] || e2e_fail "emulator sys.boot_completed != 1 within 300s"
    fi

    echo "==> adb reverse tcp:$E2E_PORT tcp:$E2E_PORT (emulator loopback -> host server)"
    "$ADB" reverse "tcp:$E2E_PORT" "tcp:$E2E_PORT" || e2e_fail "adb reverse failed"

    echo "==> Assembling direct debug + androidTest APKs"
    ./gradlew --console=plain :app:assembleDirectDebug :app:assembleDirectDebugAndroidTest

    APP_APK="app/build/outputs/apk/direct/debug/app-direct-debug.apk"
    TEST_APK="app/build/outputs/apk/androidTest/direct/debug/app-direct-debug-androidTest.apk"
    for apk in "$APP_APK" "$TEST_APK"; do
        if [ ! -f "$apk" ]; then
            e2e_fail "expected APK not found: $apk"
        fi
    done

    # pm clear leaves the package STOPPED (M3 lesson): grant, then launch
    # MainActivity explicitly so the process/receivers are live for the test.
    echo "==> Installing app, clearing data, granting SMS permissions, launching MainActivity"
    "$ADB" install -r "$APP_APK"
    "$ADB" shell pm clear app.relay.sms
    for perm in SEND_SMS RECEIVE_SMS READ_PHONE_STATE POST_NOTIFICATIONS; do
        "$ADB" shell pm grant app.relay.sms "android.permission.$perm" \
            || e2e_fail "pm grant $perm failed"
    done
    "$ADB" shell am start -n app.relay.sms/.MainActivity

    echo "==> Running RelayE2eTest (pairing -> sealed credential -> send -> claim -> radio -> drain)"
    ./gradlew --console=plain :app:connectedDirectDebugAndroidTest \
        -Pandroid.testInstrumentationRunnerArguments.class=app.relay.sms.RelayE2eTest \
        "-Pandroid.testInstrumentationRunnerArguments.RELAY_E2E_SERVER_URL=$E2E_BASE" \
        "-Pandroid.testInstrumentationRunnerArguments.RELAY_E2E_ADMIN_PASSWORD=$E2E_ADMIN_PASSWORD" \
        "-Pandroid.testInstrumentationRunnerArguments.RELAY_E2E_ADMIN_KEY=$E2E_ADMIN_PASSWORD"

    echo "==> CI + emulator-server e2e green"
else
    echo "==> Emulator-server e2e SKIPPED (RELAY_E2E not set to 1; not run, not a pass)"
    echo "==> CI green (unit/lint/assemble gate only)"
fi
