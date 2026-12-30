# Relay — self-hosted SMS gateway

Relay turns an Android phone into an SMS gateway for your own services:
send and receive SMS through a small self-hosted server with a REST API,
signed webhooks, and a built-in dashboard. No cloud account, no Google
services, and the app never becomes your default SMS app.

```
your app ──REST (scoped API key)──▶ Relay server (Bun binary + SQLite)
                                        │  WebSocket doorbell + pull-claim
                                        ▼
                                   Android phone ──SMS──▶ carrier
webhooks (HMAC-signed) ◀── server ── reports / inbound SMS ── phone
```

## Quickstart (server)

```bash
# 1. Get a binary (GitHub Release) or build: bash server/scripts/release.sh
# 2. Configure and run (LAN demo) — for production put TLS in front (see docs/RUNBOOK.md)
export RELAY_ADMIN_PASSWORD='change-me-at-least-12-chars'   # >= 12 chars
RELAY_LAN_MODE=true ./relay-server-bun-linux-x64
# Dashboard: http://<host>:8080/   API docs: http://<host>:8080/docs
```

The release binary does **not** autoload a `.env`/`relay.env` file (it is
compiled with `--no-compile-autoload-dotenv`): pass configuration via the
environment as above, or — under systemd — via
`EnvironmentFile=/var/lib/relay/relay.env` (see `deploy/relay.service`,
mode 0600). A plain `Bun` source run (`bun run src/index.ts`) does autoload
`.env`; the compiled binary does not.

Full environment reference: `server/.env.example`. Modes: TLS directly
(`RELAY_TLS_CERT`/`RELAY_TLS_KEY`) or LAN mode
(`RELAY_LAN_MODE=true`, trusted networks only — loud warning at boot).

## Pair the phone (target <60s — unmeasured, see PERF.md)

1. Install the APK (GitHub Release `direct`, or F-Droid when listed).
2. Open Relay → scan the dashboard's pairing QR. If scanning fails, expand
   "Advanced / manual entry" in the dashboard pair panel and enter those
   fields (Server URL, Pairing ID, Pairing secret) in the app's
   "Paste pairing details" fields.
3. Compare the 6-digit SAS code with the dashboard and confirm.
4. Grant SMS permissions; accept the battery/autostart prompts on the
   onboarding checklist. The Health screen tells you exactly what is
   still wrong.

## Send your first SMS (target <5min — unmeasured, see PERF.md)

Dashboard → Send tab, or:

```bash
curl -X POST https://your-server/v1/messages \
  -H "Authorization: Bearer rt_live_..." \
  -H "Idempotency-Key: my-unique-key-1" \
  -H "Content-Type: application/json" \
  -d '{"to":"+12125550123","body":"Hello from Relay"}'
```

`Idempotency-Key` is required on sends — retrying with the same key
returns the original message instead of sending a duplicate SMS.
Delivery states (`pending → claimed → sending → sent → delivered`,
plus `failed`/`unknown`/`expired`) are in `docs/blueprint/catalogs/wire.md`.

## Build from source

```bash
bash server/scripts/ci.sh     # server: typecheck, lint, tests, smokes, compile boot
bash android/scripts/ci.sh    # android: unit tests, lint, both flavors, gates
RELAY_E2E=1 bash android/scripts/ci.sh   # optional: emulator<->server loop
```

Requires Bun 1.5+ and (for Android) JDK 17 + Android SDK 37 — see
`android/SPIKES.md` for the user-space bootstrap used in development.

## Status

| Milestone | State |
|---|---|
| M0–M2 Server core (API, pairings, state machine, claim/reports) | ✅ built, 300+ tests |
| M3 Android data + telephony (marker-before-radio, receivers) | ✅ built, emulator-verified |
| M4 Connection + pairing/UI (FGS `specialUse`, WS, onboarding/health) | ✅ built, emulator E2E |
| M5 Webhook delivery, retention, dashboard | ✅ built, delivery smoke |
| M6 Release hardening (binaries, signing config, self-update, perf) | ✅ built; physical-device matrix pending (see `android/DEVICE-MATRIX.md`) |

Known honest limits: no MMS and no SMS-provider writes (by design — the
app is never the default SMS app); Android 17 withholds OTP SMS ~3h
from non-default apps; offline phones heal within the 15-minute
WorkManager pull floor. Performance numbers (including two budget
misses) are measured in [`docs/PERF.md`](docs/PERF.md).

## Documentation map

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — design synthesis + comparison summary
- [`docs/COMPARISON.md`](docs/COMPARISON.md) — Relay vs six reference projects
- [`docs/blueprint/INDEX.md`](docs/blueprint/INDEX.md) — full blueprint (units, flows, ADRs, wire contracts)
- [`docs/RUNBOOK.md`](docs/RUNBOOK.md) — operate: config, TLS, backup/restore, troubleshooting
- [`docs/PERF.md`](docs/PERF.md) — measured budgets

## License

TODO(owner): choose and add a LICENSE file before first public release
(blueprint currently assumes Apache-2.0 for F-Droid metadata in
`metadata/app.relay.sms.yml` — replace both together).
