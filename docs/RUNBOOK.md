# Relay runbook

Operational reference. Config source of truth: `server/.env.example`
(all variables, defaults). Wire/API contracts: `docs/blueprint/catalogs/wire.md`.

## Run

```bash
# systemd (see deploy/relay.service): put env in /var/lib/relay/relay.env
# (loaded via systemd EnvironmentFile, mode 0600 — the release binary
# itself does NOT autoload .env/relay.env)
systemctl enable --now relay

# direct binary
RELAY_ADMIN_PASSWORD='≥12 chars' ./relay-server-bun-linux-x64
```

Health: `GET /healthz` → always `200 {status:"ok", version}`. The handler
never depends on downstream state and never returns 503/500 — a
non-200/unreachable response means the process/socket is down, not a
degraded downstream.

## TLS (production)

Option A — binary terminates TLS: set `RELAY_TLS_CERT` +
`RELAY_TLS_KEY` together (PEM file paths; Bun loads the file contents).
Option B — reverse proxy (see `deploy/Caddyfile.example`): proxy
terminates TLS, forwards to `127.0.0.1:8080`, passes `Host`/`X-Forwarded-*`.
No ACME is built in — use Caddy's automatic HTTPS or certbot.

LAN mode (`RELAY_LAN_MODE=true`): plain HTTP + private webhook targets
allowed. Trusted networks only; a loud warning is logged at boot.
Phones additionally require the in-app LAN toggle for http:// servers
(direct flavor only; F-Droid flavor is HTTPS-only).

## First admin

First boot bootstraps the primary account from
`RELAY_ADMIN_PASSWORD` (≥12 chars, required unless LAN mode).
Dashboard login uses that password (argon2id). There is no sign-up.
Password rotation: stop server, run
`DELETE FROM settings WHERE key='admin_password_hash';` against the
SQLite file (key verified in `server/src/services/devices.ts`), then
restart with the new `RELAY_ADMIN_PASSWORD` — bootstrap re-seeds the
hash on boot (it never overwrites an existing hash).

## Pairing & devices

Target <60s operator pairing — unmeasured (see `docs/PERF.md`).
Dashboard → Devices → Pair: QR + 6-digit SAS both sides must match.
If scanning fails, expand "Advanced / manual entry" in the dashboard
pair panel and enter its Server URL, Pairing ID, and Pairing secret in
the app's "Paste pairing details" fields.
Troubleshooting: expired QR (10 min) → re-pair; `pairing_invalid` →
wrong/used/expired secret, restart pairing; phone stuck on SAS →
numbers must match exactly incl. leading zeros.

Revoke: Dashboard → Devices → Revoke (or `DELETE /v1/devices/:id`).
Phone wipes its credential, stops sync; UI shows re-pair state.

## Webhooks debug

`GET /v1/webhooks/:id/deliveries` (webhooks:manage) lists attempts,
status, last_status. Signature: `X-Relay-Signature: t=<unix>,v1=<hex>`
over `t + "." + rawBody`; verify before parsing; dedupe on
`X-Relay-Delivery-Id` (stable across retries). Dead deliveries
(`status=dead`): 4xx after 4th POST, 5xx/network after 10th,
`ssrf_blocked` = host resolves to private/reserved range (non-LAN).

## Backup & restore (rehearsed procedure)

Nightly job (03:17) writes `<db>.bak-YYYYMMDD` beside the DB,
integrity-verified, keeping newest 7. Manual:

```bash
sqlite3 data.db "VACUUM INTO 'backup.db'"; sqlite3 backup.db "PRAGMA integrity_check;"
```

Restore: stop server → replace `data.db` (and remove `-wal`/`-shm`)
with the backup → start → `/healthz` 200 → verify message list.
Never copy a live DB file without WAL (use VACUUM INTO output).
Offsite copy of `*.bak-*` is operator's job (restic etc. — not bundled).

## Upgrades

Server: stop → replace binary → start (migrations run at boot,
backup taken automatically before applying). Rollback: restore
pre-upgrade `*.bak-*` + previous binary.

Android: direct flavor checks the GitHub release feed
(`stable.json`) on start (24h throttle) and from Settings → Check for
updates; requires "install unknown apps" permission for Relay.
F-Droid flavor updates arrive via F-Droid only.

## Common failures

| Symptom | Likely cause → fix |
|---|---|
| Phone shows offline after ~3 min | FGS killed/FGS heartbeat missing → open app (restarts service), check Health screen battery/autostart steps |
| Messages stay `pending` | phone unpaired/revoked, WS down → Health → Sync now; beyond 15m it's the WorkManager floor |
| Messages stuck `unknown` | radio outcome ambiguous (callback lost) — never auto-resent; wait for late report or resolve via `POST /v1/messages/:id/resolve` (admin) |
| `401` everywhere | API key revoked or wrong scope → dashboard → API keys |
| `429` | per-key bucket 600/min burst 60 → back off; `Retry-After` header |
| `503 queue_full` | SQLite busy/full — check disk space + DB integrity |
| Webhook `ssrf_blocked` | target resolves private in non-LAN mode → use public URL or LAN mode |
| Pairing QR won't scan | rotate/flip lighting; paste fallback: expand dashboard "Advanced / manual entry" and enter Server URL, Pairing ID, and Pairing secret in the app's "Paste pairing details" fields |
| Boot: "RELAY_ADMIN_PASSWORD" error | required var missing/short in non-LAN mode — set ≥12 chars |

Scheduled sends, multi-SIM: set `subscription_ref` (`"slot:1"`,
`"sub:<id>"`, `"default"`) per message or per device default;
explicit slot that doesn't resolve fails the message (`no_sim`),
never silently falls back to the other SIM.

## Retention behavior

Terminal message bodies scrubbed (→ SHA-256 hash, phones masked) at
terminal + `RELAY_RETENTION_DAYS` (default 30). Webhook delivery
history purged after 90 days. Queued webhook payloads are snapshots
and are not altered by scrubbing.
