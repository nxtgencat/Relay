# INVENTORY — Relay (proposed system; every ID must appear in COVERAGE.md)

SHA: n/a (greenfield) · Full traceability in COVERAGE.md.

## Units

- `UNIT.server-api` — Bun.serve HTTP/WS router, auth middleware, validation (units/server-api.md)
- `UNIT.server-messages` — message state machine, claim, scheduling, pacing (units/server-messages.md)
- `UNIT.server-devices` — pairing, device registry, presence/heartbeat (units/server-devices.md)
- `UNIT.server-webhooks` — webhook CRUD, signing, delivery queue (units/server-webhooks.md)
- `UNIT.server-store` — bun:sqlite schema, migrations, retention/scrub (units/server-store.md)
- `UNIT.server-dashboard` — embedded minimal web dashboard (units/server-dashboard.md)
- `UNIT.android-app` — single-activity Compose UI, onboarding/health (units/android-app.md)
- `UNIT.android-connection` — FGS, WebSocket client, pull, WorkManager (units/android-connection.md)
- `UNIT.android-telephony` — SmsManager send, receivers, SIM selection (units/android-telephony.md)
- `UNIT.android-data` — Room outbox/markers, DataStore prefs, Keystore secrets (units/android-data.md)
- `UNIT.protocol` — versioned JSON schema: REST, WS frames, webhook payloads (units/protocol.md)

## Entry points

- `EP.rest-send` — POST /v1/messages (API client creates outbound SMS)
- `EP.rest-read` — GET /v1/messages, GET /v1/messages/:id, GET /v1/devices (API client reads state)
- `EP.pair-start` — dashboard/server creates pairing session; phone scans QR (`EP.pair-scan`)
- `EP.pair-scan` — phone completes QR pairing + registers device
- `EP.ws-connect` — phone WebSocket connect/auth (device credential)
- `EP.ws-claim` — phone claims pending messages over WS/REST pull
- `EP.sms-received` — SMS_RECEIVED broadcast → inbound pipeline
- `EP.sms-sent-result` — sent PendingIntent callback → uplink report
- `EP.sms-delivery-result` — delivery PendingIntent callback → uplink report
- `EP.heartbeat` — periodic/FGS heartbeat + presence
- `EP.boot` — BOOT_COMPLETED / MY_PACKAGE_REPLACED restart
- `EP.workmanager` — WorkManager pull/uplink-retry jobs
- `EP.webhook-tick` — scheduler delivers due webhooks (30s interval timer + on-drain)
- `EP.retention-tick` — scheduler scrubs/expires old content
- `EP.health` — GET /healthz (liveness/readiness)
- `EP.dashboard` — browser dashboard session (send test SMS, views)
- `EP.self-update` — direct-flavor update check/install
- `EP.sweeper-tick` — 30s interval timer: lease expiry, timeouts, TTL, scheduled doorbell

## Public APIs (REST)

- `API.send-message` — POST /v1/messages
- `API.bulk-send` — POST /v1/messages/bulk
- `API.list-messages` — GET /v1/messages
- `API.get-message` — GET /v1/messages/:id
- `API.cancel-message` — DELETE /v1/messages/:id
- `API.list-devices` — GET /v1/devices
- `API.get-device` — GET /v1/devices/:id
- `API.create-pairing` — POST /v1/pairings
- `API.poll-pairing` — GET /v1/pairings/:id (dashboard side)
- `API.complete-pairing` — POST /v1/pairings/:id/complete (phone side)
- `API.revoke-device` — DELETE /v1/devices/:id
- `API.rotate-device-credential` — POST /v1/devices/:id/rotate-credential
- `API.create-key` — POST /v1/api-keys
- `API.list-keys` — GET /v1/api-keys
- `API.revoke-key` — DELETE /v1/api-keys/:id
- `API.create-webhook` — POST /v1/webhooks
- `API.list-webhooks` — GET /v1/webhooks
- `API.update-webhook` — PATCH /v1/webhooks/:id
- `API.delete-webhook` — DELETE /v1/webhooks/:id
- `API.list-webhook-deliveries` — GET /v1/webhooks/:id/deliveries (no payload field)
- `API.device-claim` — POST /v1/device/messages/claim
- `API.device-report` — POST /v1/device/messages/:id/report
- `API.device-heartbeat` — POST /v1/device/heartbeat
- `API.device-inbound` — POST /v1/device/inbound
- `API.healthz` — GET /healthz
- `API.openapi` — GET /openapi.json
- `API.auth-login` — POST /v1/auth/login (dashboard)
- `API.auth-logout` — POST /v1/auth/logout
- `API.device-rotate` — POST /v1/device/rotate-credential (phone self-rotate)
- `API.resolve-message` — POST /v1/messages/:id/resolve (operator resolves `unknown`)

## WS events / topics

- `WS.device-topic` — topic `device:<id>` server→phone commands
- `WS.account-topic` — topic `account:<id>` server→dashboard/API live events
- `WS.cmd-claim-available` — {type:"messages.available", ids:[...]} doorbell-over-WS
- `WS.evt-message` — {type:"message.updated", message:{...}} dashboard feed
- `WS.evt-device` — {type:"device.presence", device_id, online} dashboard feed
- `WS.cmd-disconnect` — {type:"device.revoked"} force phone disconnect

## Data model

- `DB.accounts` `DB.api_keys` `DB.devices` `DB.pairings` `DB.messages` `DB.message_events` `DB.inbound_messages` `DB.webhooks` `DB.webhook_deliveries` `DB.idempotency_keys` `DB.settings`
- Android Room: `DBR.outbox` `DBR.markers` `DBR.inbound_queue` `DBR.uplink_queue`

## Config keys (server env/file)

- `CFG.port` `CFG.host` `CFG.db_path` `CFG.auth_admin_password` `CFG.tls_cert_file` `CFG.tls_key_file` `CFG.lan_mode` `CFG.public_url` `CFG.retention_days` `CFG.message_ttl_seconds` `CFG.max_send_attempts` `CFG.webhook_timeout_ms` `CFG.log_level` `CFG.webhook_master_key` `CFG.session_secret` `CFG.sms_per_minute_default`

## Errors

- `ERR.validation` (400) `ERR.unauthorized` (401) `ERR.forbidden-scope` (403) `ERR.not_found` (404) `ERR.idempotency-conflict` (409/422) `ERR.rate-limited` (429) `ERR.queue-backpressure` (503) `ERR.internal` (500) `ERR.payload-too-large` (413) `ERR.pairing-invalid` (401) `ERR.conflict` (409)

## Flows

- `FLOW.outbound-send` `FLOW.inbound-receive` `FLOW.delivery-report` `FLOW.pairing` `FLOW.webhook-delivery` `FLOW.reconnect-recovery` `FLOW.boot-update`
