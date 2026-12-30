# COVERAGE — inventory ID → location

SHA: n/a (greenfield)

## Units
`UNIT.server-api` units/server-api.md · `UNIT.server-messages` units/server-messages.md · `UNIT.server-devices` units/server-devices.md · `UNIT.server-webhooks` units/server-webhooks.md · `UNIT.server-store` units/server-store.md · `UNIT.server-dashboard` units/server-dashboard.md · `UNIT.android-app` units/android-app.md · `UNIT.android-connection` units/android-connection.md · `UNIT.android-telephony` units/android-telephony.md · `UNIT.android-data` units/android-data.md · `UNIT.protocol` units/protocol.md

## Entry points (all traced in flows/)
`EP.rest-send` flows/outbound-send.md · `EP.rest-read` flows/outbound-send.md · `EP.pair-start` flows/pairing.md · `EP.pair-scan` flows/pairing.md · `EP.ws-connect` flows/pairing.md, flows/reconnect-recovery.md · `EP.ws-claim` flows/outbound-send.md · `EP.sms-received` flows/inbound-receive.md · `EP.sms-sent-result` flows/delivery-report.md · `EP.sms-delivery-result` flows/delivery-report.md · `EP.heartbeat` flows/reconnect-recovery.md · `EP.boot` flows/boot-update.md, flows/reconnect-recovery.md · `EP.workmanager` flows/reconnect-recovery.md · `EP.webhook-tick` flows/webhook-delivery.md · `EP.retention-tick` flows/boot-update.md · `EP.health` flows/boot-update.md · `EP.dashboard` flows/pairing.md, units/server-dashboard.md · `EP.self-update` flows/boot-update.md · `EP.sweeper-tick` flows/boot-update.md, catalogs/wire.md

## APIs
`API.send-message` `API.bulk-send` `API.list-messages` `API.get-message` `API.cancel-message` `API.list-devices` `API.get-device` `API.create-pairing` `API.poll-pairing` `API.complete-pairing` `API.revoke-device` `API.rotate-device-credential` `API.create-key` `API.list-keys` `API.revoke-key` `API.create-webhook` `API.list-webhooks` `API.update-webhook` `API.delete-webhook` `API.device-claim` `API.device-report` `API.device-heartbeat` `API.device-inbound` `API.healthz` `API.openapi` `API.auth-login` `API.auth-logout` `API.device-rotate` `API.resolve-message` `API.list-webhook-deliveries` — catalogs/api.md, catalogs/wire.md (+ owning unit per row)

## WS
`WS.device-topic` `WS.account-topic` `WS.cmd-claim-available` `WS.cmd-disconnect` `WS.evt-message` `WS.evt-device` — catalogs/ws-events.md

## Data
`DB.accounts` `DB.api_keys` `DB.devices` `DB.pairings` `DB.messages` `DB.message_events` `DB.inbound_messages` `DB.webhooks` `DB.webhook_deliveries` `DB.idempotency_keys` `DB.settings` — catalogs/data-model.md, units/server-store.md
`DBR.outbox` `DBR.markers` `DBR.inbound_queue` `DBR.uplink_queue` — catalogs/data-model.md, units/android-data.md

## Config
`CFG.port` `CFG.host` `CFG.db_path` `CFG.auth_admin_password` `CFG.tls_cert_file` `CFG.tls_key_file` `CFG.lan_mode` `CFG.public_url` `CFG.retention_days` `CFG.message_ttl_seconds` `CFG.max_send_attempts` `CFG.webhook_timeout_ms` `CFG.log_level` `CFG.webhook_master_key` `CFG.session_secret` `CFG.sms_per_minute_default` — catalogs/config.md, catalogs/wire.md

## Errors
`ERR.validation` `ERR.unauthorized` `ERR.forbidden-scope` `ERR.not_found` `ERR.idempotency-conflict` `ERR.rate-limited` `ERR.queue-backpressure` `ERR.internal` `ERR.payload-too-large` `ERR.pairing-invalid` `ERR.conflict` — catalogs/errors.md, catalogs/wire.md

Counts (script-verified): 112 inventory IDs, 112 covered, 18 entry points traced — see ledger/final report for run output.

## Flows
`FLOW.outbound-send` flows/outbound-send.md · `FLOW.inbound-receive` flows/inbound-receive.md · `FLOW.delivery-report` flows/delivery-report.md · `FLOW.pairing` flows/pairing.md · `FLOW.webhook-delivery` flows/webhook-delivery.md · `FLOW.reconnect-recovery` flows/reconnect-recovery.md · `FLOW.boot-update` flows/boot-update.md
