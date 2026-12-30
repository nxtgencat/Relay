# UNIT.server-webhooks — signed webhook delivery

SHA: n/a (greenfield) · Prerequisites: `server-store.md`, `protocol.md` · Critical: CC-04

1. **Purpose**: webhook CRUD + reliable signed delivery. Delivery executed SERVER-side (unlike capcom6 device-executed [CODE] — server has stable network/power).
2. **Position**: domain + scheduler. Deps: store, api.
3. **Data model**: `DB.webhooks`, `DB.webhook_deliveries` (attempt count, next_attempt_at, last_status).
4. **Public interface**: `API.create/list/update/delete-webhook`; consumes message/device events; `EP.webhook-tick`.
5. **Behavior**: frozen spec in `catalogs/wire.md` §Webhooks (events incl. `message.cancelled`, `device.revoked`; signing string `"<unix-seconds>.<rawBody>"`; secret_enc AES-256-GCM under `CFG.webhook_master_key` or first-boot-generated `DB.settings` key; test vector there). This unit subordinate to wire.md.
6. **Retry**: attempts at 0, 30s, 2m, 10m, 45m, 2h, 6h, 12h, 24h, 48h (max 10); 3xx/4xx (≠429) dead after 4th POST (Round-3 nit supersedes "3rd"); `Retry-After` honored as floor ≤1h. Timeout 10s (`CFG.webhook_timeout_ms`). Drain runs on the shared 30s tick (as-built deviation from immediate-on-enqueue).
7. **SSRF guard**: resolve host, block private/reserved/link-local/multicast IPv4+IPv6, re-check at connect time (rebind mitigation: pin resolved IP for request [PROPOSED]), own-API URL rejected (TextBee pattern [CODE]).
8. **Rules**: R-WH-001 never deliver to blocked ranges; R-WH-002 stable delivery-id across retries; R-WH-003 fresh timestamp per attempt.
9. **Edge cases**: DNS TOCTOU, redirect → do not follow (3xx = terminal-ish per budget), huge response body discard >64KB.
10. **Tests**: signature vectors; retry schedule fake-clock; SSRF blocklist table; redirect handling.
11. **Rebuild notes**: drain loop via 30s interval timer (Bun.cron is minute-granular, ADR-009) + immediate drain on enqueue; claim rows with lease to avoid double-send across restarts (single-process MVP: in-process lock ok, still lease).
12. **Decisions**: ADR-005 (in ARCHITECTURE). **Source map**: TextBee webhooks [CODE], httpSMS JWT-signing (rejected: plain HMAC simpler for receivers) [CODE].
