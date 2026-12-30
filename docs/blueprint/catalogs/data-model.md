# Catalog: data model

SHA: n/a (greenfield) · Server SQLite (UNIT.server-store), phone Room (UNIT.android-data)

## Server (`bun:sqlite`, WAL)

| Table | Key columns | Constraints/indexes |
|---|---|---|
| `DB.accounts` | id, name, created_at | PK id |
| `DB.api_keys` | id, account_id→accounts, name, prefix, lookup_hash UNIQUE, scopes_json, created_at, last_used_at, revoked_at | idx account |
| `DB.devices` | id, account_id, name, credential_hash UNIQUE, model, android_version, app_version, last_seen_at, online_state, sims_json, sms_per_minute?, revoked_at, created_at | idx account |
| `DB.pairings` | id, account_id, secret_hash, state(open/used/expired), expires_at, created_at, device_id? | idx expires |
| `DB.messages` | id, account_id, device_id?, direction(out/in), to_addr, from_addr?, body, body_hash?, subscription_ref?, state, client_ref?, scheduled_at, expires_at, attempts, claimed_by?, claimed_at?, lease_expires_at?, parts_json?, sent_at, delivered_at, error_code, received_at?, created_at, updated_at (types: TEXT ids/enums, INTEGER epochs-ms/attempts, CHECK state enum) | idx (state,scheduled_at), idx (account_id,created_at); idempotency lives ONLY in `DB.idempotency_keys` (wire.md) |
| `DB.message_events` | id, message_id→messages, from_state, to_state, reason, at | idx message |
| `DB.inbound_messages` | id, account_id, device_id, dedupe_key, from_addr, body (NULLABLE since migration 0001 scrub), received_at, created_at | UNIQUE(device_id,dedupe_key) |
| `DB.webhooks` | id, account_id, url, events_json, secret_enc, enabled, created_at | idx account |
| `DB.webhook_deliveries` | id(=delivery_id), webhook_id→webhooks, event_type, payload_json, attempts, next_attempt_at, last_status, status(pending|claimed|delivered|dead), lease_expires_at?, created_at | idx (next_attempt_at,status) |
| `DB.idempotency_keys` | account_id, key, fingerprint, message_id?→messages, batch_id?, response_json, created_at, expires_at | PK(account_id,key) |
| `DB.settings` | key PK, value | webhook master key, schema notes |

States enum (contract): `pending claimed sending sent delivered failed unknown expired cancelled`; terminal = delivered/failed/expired/cancelled. Inbound FROZEN (wire.md): `DB.inbound_messages` system of record + mirror `DB.messages(direction=in,state=delivered)` same id/tx. Scrub: body→NULL, body_hash=SHA256(body) hex (mirror row; inbound record body→NULL only), phone fields masked `***`+last4 (as-built M5).

## Phone Room

| Table | Key columns |
|---|---|
| `DBR.markers` | message_id PK, state, sub_ref, updated_at |
| `DBR.outbox` | message_id PK, payload_json, claimed_at |
| `DBR.inbound_queue` | dedupe_key PK, payload_json, attempts, next_at |
| `DBR.uplink_queue` | id PK autoincrement, kind, payload_json, attempts, next_at |
