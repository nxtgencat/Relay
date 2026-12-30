# Relay — Performance (measured vs §6 budgets)

Measured 2026-12-30 on the development machine below. Every number
here is a real run on that machine (§ Method); anything not run is
marked UNMEASURED, never estimated. The probe is a manual/report
tool (`server/scripts/perf-probe.ts`), deliberately **not** part of
the CI gate: budgets are targets, and regressions should be visible
in this document, not block unrelated work.

| Budget (ARCHITECTURE §6) | Target | Measured | Verdict |
|---|---|---|---|
| Server cold start | <100ms to /healthz 200 | **127.9ms median** (x5 compiled binary: 124.4 / 125.7 / 127.9 / 130.8 / 138.0ms) | **MISS** |
| API p95 (ex-phone) | <10ms local | healthz p95 0.013ms · list p95 0.562ms · send p95 0.848ms · claim p95 1.000ms (in-process, n=200 each) | **PASS** (in-process; socket-level UNMEASURED — see below) |
| Server→phone delivery p95 (connected) | <1s | service-level send→claim p95 1.573ms (n=100, doorbell-less); HTTP claim p95 1.000ms | **PASS** service-level / connected phone leg **UNMEASURED** |
| Phone offline heal | ≤15m (WorkManager floor) | not exercised in this measurement pass | **UNMEASURED** |
| Android cold start | <1s | **2007ms median** TotalTime (x5: 1816 / 1872 / 2007 / 2856 / 3004ms), emulator `relay-m3`, direct **debug** APK | **MISS** (emulator + debug build; physical device pending) |
| Idle battery | document %/day (target <2%/day FGS-on) | emulator cannot measure this | **UNMEASURED** (physical device pending) |
| Pairing | <60s operator | pairing flow exercised programmatically (probe setup), not operator-timed | **UNMEASURED** |
| First SMS (clean machine) | <5min | not run as a clean-machine timed runbook test | **UNMEASURED** |
| Throughput SMS | carrier-bound; pacing default 30/min/device, configurable | k6 load script written (`server/load/k6-api.js`) but **not executed** — no k6 binary on this machine | **UNMEASURED** (script ready) |

Headline misses, honestly: server cold start misses its 100ms budget
by ~28% on this machine (compiled binary, warm page cache), and
Android cold start misses 1s on the emulator with a debug build.
Follow-up decisions (tighter boot path, release-build/physical-device
Android numbers) belong to the controller.

## Method

### Server cold start (`server/scripts/perf-probe.ts`, part a)

Compiled binary `dist/relay-server-bun-linux-x64` (argv[2] override
supported; `bun server/src/index.ts` fallback when no dist binary
exists). x5 sequential spawns, each with a fresh temp DB,
`RELAY_LAN_MODE=true`, `RELAY_ADMIN_PASSWORD=perf-probe-password-1`,
unique ports 18101–18105, `HOST=127.0.0.1`. Timer starts at spawn;
`/healthz` polled every 10ms over a real socket until the first 200;
each server then killed with SIGTERM. Poll granularity adds up to
10ms quantization — even subtracting the full quantum, the median
stays above 100ms. An earlier run in the same session (first-ever
spawn of the 171MB binary, cold page cache, emulator booting
concurrently) showed a 214ms first sample; the table above is the
final clean run with no concurrent load.

### API latency (probe part b) — in-process, no socket

`buildApp(...)` driven via `app.fetch` directly against a migrated
`:memory:` DB (same harness shape as `scripts/smoke-fake-phone.ts`):
real HTTP handlers, auth, validation and services, but **no TCP
socket** — socket-level latency is UNMEASURED until the k6 script
is run against a live server. Seed before measuring: `bootstrapAccount`
+ the HTTP pairing flow (device credential + scoped API key), then
1000 volume rows via raw `repos.insertMessage` inserts (no
`message_events`): 800 delivered-terminal aged 1 day with bodies
intact (retention scrub is cron-only and never fires here), 200
pending with future `scheduled_at`. n=200 sequential iterations
each, status asserted every iteration:

- `GET /healthz` → p50 0.004ms, p95 0.013ms
- `GET /v1/messages?limit=50` (admin session cookie) → p50 0.300ms, p95 0.562ms
- `POST /v1/messages` (API key, unique `Idempotency-Key`, assert 201) → p50 0.530ms, p95 0.848ms
- `POST /v1/device/messages/claim` (device credential, `{max:1}`) → p50 0.496ms, p95 1.000ms — consumes exactly the 200 due pending messages created by the send loop (asserted 1 claimed per iteration)

Two labelled overrides keep the limiter/pacing from distorting
latency (they measure the limiter, not the handler, otherwise):
API-key limiter raised to 100000/min burst 100000 via the `buildApp`
test seam, and `RELAY_SMS_PER_MINUTE=10000` for the claim pacing
bucket. Production defaults remain 600/min burst 60 and 30/min.

### Server→phone claim path (probe part c) — service-level, doorbell-less

Each of n=100 samples: `sendMessage(deps, …)` then
`claimMessages(deps, device, 10)`, asserting the claimed batch
contains the just-sent id. The injected `publish` is a no-op and
there is no WebSocket socket, so this measures the server-side
queue path only — the connected-phone leg (WS doorbell → phone
pull → radio) is UNMEASURED here. p50 0.730ms, p95 1.573ms.

### Android cold start

AVD `relay-m3` booted headless per `android/scripts/ci.sh`
(`-no-window -no-audio -no-snapshot -gpu swiftshader_indirect`),
`sys.boot_completed=1` (Android 17 / SDK 37). The direct **release**
APKs on disk are unsigned (no signing env in this session) and
cannot be installed, so the direct **debug** APK
(`app-direct-debug.apk`, 22195607 bytes) was installed instead —
labelled debug throughout; a release build will differ. After an
unmeasured warm launch: 5× `am force-stop` + `am start -W -n
app.relay.sms/.MainActivity`, parsing `TotalTime`. Emulator killed
afterwards. Emulator + swiftshader + debug is a pessimistic
stand-in for a physical release install; the <1s budget verdict on
real hardware is pending a physical device.

### k6 load script (`server/load/k6-api.js`) — written, not executed

`which k6` is empty on this machine, so the script was **not
executed**. It syntax-checks clean (`node --check` on an `.mjs`
copy; `bun build --external k6 --external 'k6/*'` bundles it;
`bun lint` clean via the `/* global __ENV, __VU, __ITER */`
declaration). Scenarios: `healthz` constant 10 VUs/30s;
`send_claim` ramping VUs (0→2→5→0 staged) doing send→claim cycles
with fresh idempotency keys. `setup()` logs in, completes a pairing
(SAS computed in-script with k6 crypto) and mints an API key.
`BASE_URL` env, default `http://127.0.0.1:8080`. Running it is the
open socket-level measurement.

### Artifact sizes (stat of built outputs present on disk)

| Artifact | Bytes | MiB |
|---|---|---|
| `dist/relay-server-bun-linux-x64` | 171043344 | 163.12 |
| `dist/relay-server-bun-linux-x64-musl` | 157105744 | 149.83 |
| `dist/relay-server-bun-linux-arm64` | 154521008 | 147.36 |
| `dist/relay-server-bun-linux-arm64-musl` | 143584784 | 136.93 |
| `android/.../direct/debug/app-direct-debug.apk` | 22195607 | 21.17 |
| `android/.../fdroid/debug/app-fdroid-debug.apk` | 22195607 | 21.17 |
| `android/.../direct/release/app-direct-release-unsigned.apk` | 2958860 | 2.82 |
| `android/.../fdroid/release/app-fdroid-release-unsigned.apk` | 2941532 | 2.81 |

Server sizes are the Bun single-binary runtime + app; there is no
separate runtime install. Release APKs are unsigned in this
session (no `RELAY_KEYSTORE_*` env); sizes are of the outputs as built.

## Host / environment

- CPU: 12th Gen Intel Core i5-12450H (12 logical CPUs reported)
- RAM: 23990091776 bytes (~22.3 GiB)
- OS: Linux x64, kernel 7.3.0-28-generic (Ubuntu)
- Bun: 1.5.0
- Server binary: `dist/relay-server-bun-linux-x64` (M6 Task 1 build, present on disk)
- Android: emulator AVD `relay-m3`, Android 17 (SDK 37), swiftshader_indirect, direct debug APK
- Measured: 2026-12-30 (server probe 2026-12-30T06:42:53Z; Android cold-start runs same session)

Reproduce: `bun server/scripts/perf-probe.ts [path-to-compiled-binary]`
prints the single-JSON summary this table is drawn from (host, bun,
cold starts, API p50/p95/n, claim path, sizes, seed + method notes).
