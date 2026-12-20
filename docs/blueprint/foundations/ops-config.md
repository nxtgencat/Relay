# Foundation: observability & config

SHA: n/a (greenfield)

Logging: structured JSON lines to stdout (Bun has no built-in structured logger [DOC §13]) — fields `{ts, level, unit, msg, ...}`; NEVER log message bodies, tokens, pairing secrets. Levels via `CFG.log_level`.

Config: server = env vars (`CFG.*` in INVENTORY) with `.env` autoload + `--env-file` [DOC §12]; fail-fast on missing admin password in non-LAN mode (TextBee startup-checks pattern [CODE]). Phone = DataStore prefs (non-secret) + Keystore-sealed secrets.

Health/metrics (MVP): `API.healthz` only. `/metrics` Prometheus = Phase 2 (capcom6 ships it [CODE]; not MVP-critical).

Scheduling: `Bun.cron` in-process for webhook drain + retention tick [DOC §13]; OS-cron registration not used in compiled binary (unsupported inside standalone executables [DOC §13]).

Rate limiting: server-side hand-rolled token bucket per account+key (no Bun built-in [DOC §13]): API burst, plus **per-device SMS pacing** (carrier protection, configurable `sms_per_minute` per device; TextBee waves + httpSMS pacing [CODE]). Returns `ERR.rate-limited` 429 + `Retry-After`.
