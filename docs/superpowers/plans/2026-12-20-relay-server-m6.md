# Relay M6 (hardening/release) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (sequential, one subagent at a time). Steps use checkbox (`- [ ]`) syntax.

**Goal:** Shippable release artifacts: server binaries + checksums + deploy units, signed/minified Android releases for direct/fdroid, direct-flavor self-update, measured performance budgets, README + runbook.

**Architecture:** Release workflow (GitHub Actions on tag) builds server cross-binaries + Android APKs, publishes checksums and `feed/stable.json`; self-update consumes that feed (direct flavor only). Local scripts mirror CI so everything is reproducible without GitHub.

**Tech Stack:** As M2/M5 + `bun build --compile` targets, R8 minify, PackageInstaller, k6 (operator tool), perf probe script.

**Spec:** `docs/blueprint/decisions/ADR-007-distribution.md`, `units/server-dashboard.md` (n/a), `flows/boot-update.md` (self-update), `docs/ARCHITECTURE.md` §6 budgets, `testing/strategy.md`.

## Global Constraints

- No Google services in any artifact (CI gates stay); fdroid channel gets NO updater code (stub behind interface).
- Release versions from tags/properties only; no timestamps or git hashes baked into binaries/APKs (reproducibility).
- Self-update: https feed only, apk_url pinned to github.com `/releases/download/` pattern, size cap 100MB, SHA-256 verified before install, install permission gated.
- Perf claims: measured numbers in `docs/PERF.md` with PASS/FAIL vs budgets; unmeasurable-on-emulator items marked pending-physical-device, never claimed.

---

### Task 1: Server release packaging, deploy artifacts, CI workflows

**Files:** Create `server/scripts/release.sh`, `server/scripts/gen-feed.sh`, `deploy/relay.service`, `deploy/Dockerfile`, `deploy/Caddyfile.example`, `.github/workflows/ci.yml`, `.github/workflows/release.yml`.

**Interfaces:**
- `release.sh [tag]`: builds `dist/relay-server-<target>` for `bun-linux-x64`, `bun-linux-arm64`, `bun-linux-x64-musl`, `bun-linux-arm64-musl` with `--compile --bytecode --minify --sourcemap=linked --no-compile-autoload-dotenv --no-compile-autoload-bunfig`, writes `dist/SHA256SUMS`, boot-smokes host-native binary (fresh temp DB, /healthz 200, / 200 Relay, SIGTERM 0), prints sizes. `dist/` gitignored.
- `gen-feed.sh <tag> <apk-path> <apk-url>`: emits feed JSON `{version_code, version_name, apk_url, sha256, size_bytes}` parsing versionCode from `android/app/build.gradle.kts` defaultConfig (or $VERSION_CODE override).

- [ ] Step 1: Write release.sh; run locally; boot-smoke host binary; record sizes in report.
- [ ] Step 2: GitHub workflows (verify action versions via web at write time — latest stable, pinned majors): ci.yml (push/PR branches build+main: server job ci.sh, android job ci.sh w/ SDK install), release.yml (tag v*: server release.sh, android direct release assemble, gen-feed with repo download URL, softprops/action-gh-release upload dist/* + APK + feed.json as `stable.json` asset).
- [ ] Step 3: deploy artifacts (systemd hardened unit, scratch Dockerfile non-root + HEALTHCHECK, Caddyfile TLS example).
- [ ] Step 4: bash server/scripts/ci.sh still green. Commit `feat(release): server packaging, deploy artifacts, CI workflows`.

### Task 2: Android release hardening + F-Droid metadata

**Files:** Modify `android/app/build.gradle.kts` (signing from env, minify release, version props), `android/app/proguard-rules.pro`, create `metadata/app.relay.sms.yml`, `android/scripts/repro-check.sh`; add release assembles to `android/scripts/ci.sh`.

**Interfaces:**
- Signing: `signingConfigs.release` created only when env `RELAY_KEYSTORE_PATH`+`RELAY_KEYSTORE_PASSWORD`+`RELAY_KEY_ALIAS`+`RELAY_KEY_PASSWORD` all set (else unsigned + Gradle warning printed). Never commit keystore.
- Versions: `versionCode`/`versionName` from `-PversionCode`/`-PversionName` gradle properties, defaults 1 / "0.1.0".
- Release: minify+shrinkResources true; keep rules for Room3 entities/DAOs (schema-exported), kotlinx.serialization DTOs (@Serializable), OkHttp. `lintVitalRelease` must pass.
- `repro-check.sh`: two clean `assembleFdroidRelease` builds (unsigned ok), compare sha256 of APKs, exit code reflects equality (timestamps normalized by AGP by default — record actual result honestly).
- F-Droid metadata `metadata/app.relay.sms.yml` per fdroiddata format (verify fields from f-droid.org docs at write time): ApplicationID app.relay.sms, License `Apache-2.0` (TODO owner-confirm comment), SourceCode/IssueTracker from `git remote get-url origin` if present else placeholder to fix at first tag, Category Connectivity, Summary/Description, Builds[0] placeholder commit `v0.1.0` gradle [[yes]] subdir android.

- [ ] Step 1: Modify build config; assembleDirectRelease + assembleFdroidRelease green incl R8; smoke: install release APK on emulator (adb install) launches.
- [ ] Step 2: repro-check run twice → record hashes (equal or exact diff noted).
- [ ] Step 3: ci.sh gains release assembles. Commit `feat(android): release hardening, signing config, fdroid metadata`.

### Task 3: Direct-flavor self-update

**Files:** Create `android/app/src/main/java/app/relay/sms/update/UpdateCheck.kt` (interface + state), `android/app/src/direct/java/app/relay/sms/update/AppUpdater.kt`, `android/app/src/fdroid/java/app/relay/sms/update/NoopUpdateChecker.kt`, Settings UI row, tests.

**Interfaces:**
- `UpdateChecker` (main): `state: StateFlow<UpdateUiState>`, `suspend fun checkNow()`, `suspend fun downloadAndInstall()`. States: Idle/Checking/UpToDate/UpdateAvailable(versionName)/Downloading(pct)/ReadyToInstall(file)/NeedsPermission/Failed(code enum: NETWORK, FEED_INVALID, URL_NOT_ALLOWED, TOO_LARGE, CHECKSUM_MISMATCH, INSTALLER).
- Feed URL: BuildConfig.FEED_URL from gradle property `relay.feedUrl` (default "" → Disabled state silently). Direct flavor only sets it when property present.
- Validation: apk_url must match `https://github.com/<owner>/<repo>/releases/download/<tag>/<file>.apk` regex (host github.com exact); sha256 /^[0-9a-f]{64}$/; size_bytes ≤100MB and == downloaded length; version_code > current longVersionCode.
- Download: OkHttp streaming to cacheDir `update-<vc>.apk.part`, progress callback, SHA-256 streaming verify, atomic rename; mismatch → delete + Failed(CHECKSUM_MISMATCH).
- Install: PackageInstaller SessionParams(MODE_FULL_INSTALL), commit with status PendingIntent to a receiver (direct flavor) — on STATUS_PENDING_USER_ACTION launch confirm activity intent from PendingIntent (API31+ USER_ACTION_NOT_REQUIRED when updating own sideloaded app may skip). Gate: `packageManager.canRequestPackageInstalls()` else NeedsPermission + intent ACTION_MANAGE_UNKNOWN_APP_SOURCES.
- Auto-check: on app start (MainActivity/AppContainer init, direct only) if lastCheck >24h (DataStore `last_update_check_at`) → checkNow() silent (no download). Settings row: "Check for updates" + state text; fdroid flavor shows "Updates via F-Droid" row, checker always Unsupported.
- Permissions: REQUEST_INSTALL_PACKAGES only in direct flavor manifest (src/direct/AndroidManifest.xml merge).

- [ ] Step 1: Failing tests: feed validation table (host/path/sha/size/version), state transitions w/ fake downloader+installer seams, checksum mismatch deletes file, permission gate, fdroid noop returns Unsupported.
- [ ] Step 2: Run fail. Step 3: Implement. Step 4: ci green (both flavors). Commit `feat(android): direct-flavor self-update from signed-by-checksum feed`.

### Task 4: Performance measurement vs §6 budgets

**Files:** Create `server/scripts/perf-probe.ts`, `server/load/k6-api.js`, `docs/PERF.md` (controller-committed), extend `server/scripts/ci.sh`? NO — perf probe is manual/report, not a gate (budgets are targets, regressions visible not blocking) — document in PERF.md.

**Interfaces:**
- `perf-probe.ts`: (a) cold start: spawn compiled binary (path arg or build temp) x5, time to first /healthz 200; (b) API p95: in-app fetch loops (healthz, list messages seeded 1000 rows, send, claim) n=200 each compute p50/p95; (c) server→phone connected delivery: in-process publish→claim latency loop n=100 (service-level, no WS socket — label as such); print JSON summary.
- `k6-api.js`: operator script (setup logs in, creates device via pairing-complete API flow, scenarios: healthz 60s, send+claim cycle) — syntax-valid JS; if k6 binary unavailable locally, note "not executed here" in PERF.md.
- Android cold start: emulator `am start -W` x5 median (script inline in report generation; record in PERF.md).
- `docs/PERF.md`: table budget vs measured vs verdict (PASS/ MISS/UNMEASURED-device-pending) + method + date + host specs. Battery %/day = UNMEASURED (emulator), physical pending.

- [ ] Step 1: Write probe; run; record numbers. Step 2: k6 script written (executed only if k6 present). Step 3: Android cold-start measured on emulator. Step 4: PERF.md committed by controller. Commit (server) `feat(server): perf probe + k6 load script`.

### Task 5: README + runbook (controller)

**Files:** Create `README.md`, `docs/RUNBOOK.md`; update `docs/ARCHITECTURE.md` status.

- [ ] Step 1: README: what Relay is, screenshot-less quickstart (server binary env+run+dashboard, Android APK direct/F-Droid-pending), build-from-source commands, docs map, status table M0–M6 with physical-device pending honesty.
- [ ] Step 2: RUNBOOK: config/env table, TLS (binary certs + Caddy), LAN mode warnings, pairing/revoke troubleshooting, backup/restore rehearsal, upgrade procedure, logs/health, webhook debugging (deliveries API), retention behavior, disk-full/DB-locked responses, uninstall/wipe.
- [ ] Step 3: Coverage script PASS; both ci suites green fresh (controller). Commit docs.

## Self-review

Coverage: EP.self-update (T3), deployment.md release (T1/T2), §6 budgets (T4 measured), DX docs (T5). License choice + repo URL for metadata/feed are owner-confirm items logged at T2/T5, not silently finalized.
