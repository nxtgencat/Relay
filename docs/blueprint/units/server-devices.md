# UNIT.server-devices — pairing, registry, presence

SHA: n/a (greenfield) · Prerequisites: `server-store.md`, `server-api.md` · Critical: CC-03

1. **Purpose**: pairing sessions, device credentials, heartbeat/presence, revocation.
2. **Position**: domain. Deps: store, api (publishes presence).
3. **Data model**: `DB.pairings`, `DB.devices` (catalogs/data-model.md).
4. **Public interface**: `API.create-pairing/poll-pairing/complete-pairing`, `API.list/get/revoke-device`, `API.rotate-device-credential`, `API.device-heartbeat`.
5. **Behavior**:
   - Pairing: dashboard `API.create-pairing` → `{pairing_id, qr_payload}` where payload = `server_url + pairing_secret(128-bit) + pairing_id`. Server stores SHA-256(secret), TTL 10 min, single-use. Phone `EP.pair-scan` → `API.complete-pairing` (Bearer = pairing_secret, one-time) with device name/SIM info → server mints `device_id` + credential (shown once). Optional SAS: both sides display 6-digit code from HMAC(secret‖ids), user confirms on phone before credential accepted — REQUIRED when phone on different network than QR scan context [PROPOSED].
   - Presence: heartbeat (WS ping + REST `API.device-heartbeat`, default 60s while FGS on; WorkManager periodic 15m fallback) → `last_seen_at`, `online` derived if <3×interval. `WS.evt-device` on transitions only (debounce 30s).
   - Revoke: credential deleted (hash row gone), WS closed (`WS.cmd-disconnect`), pending claims released.
6. **Events**: `device.online/offline/revoked` webhooks.
7. **Config**: none server-side; heartbeat interval pushed in claim/heartbeat response (TextBee device-config pattern [CODE]).
8. **Rules**: R-DEV-001 pairing secret never stored plaintext, single-use; R-DEV-002 revoked device cannot claim/report (401); R-DEV-003 credential rotation invalidates old immediately.
9. **Edge cases**: two phones complete same pairing (first wins, second 409); clock skew (server time authoritative); SIM change heartbeat updates info only.
10. **Tests**: pairing expiry/replay/race; rotation; presence flapping debounce.
11. **Rebuild notes**: pairing endpoints rate-limited (TextBee: code attempts caps [CODE]) — 5/min/IP create, 30/min/IP complete.
12. **Decisions**: ADR-003. **Source map**: TextBee device-links [CODE], NectarLink SAS [CODE], capcom6 registration [CODE].
