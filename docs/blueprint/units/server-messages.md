# UNIT.server-messages — state machine & queue

SHA: n/a (greenfield) · Prerequisites: `server-store.md`, `protocol.md` · Critical: CC-01, CC-02, CC-07

1. **Purpose**: owns outbound lifecycle + claim + pacing + expiry. Never sends SMS itself (phone radio via `UNIT.android-telephony`).
2. **Position**: core domain. Deps: store. Called by server-api, webhook-tick.
3. **Data model**: `DB.messages` (catalogs/data-model.md), `DB.idempotency_keys`, `DB.message_events` (append-only transition log).
4. **Public interface**: `API.send-message/bulk-send/list/get/cancel`, `API.device-claim/report`. Side effects: WS doorbell publish, webhook enqueue.
5. **State machine** [PROPOSED]:

| From → To | Trigger | Guard |
|---|---|---|
| — → `pending` | API send (after idempotency check) | valid device or device pool |
| `pending` → `claimed` | phone claim | atomic UPDATE…RETURNING; lease 15 min |
| `claimed` → `pending` | lease expiry, phone never marked radio | attempts < max |
| `claimed` → `expired` | TTL exceeded unclaimed | attempts ≥ max_send_attempts |
| `claimed` → `sending` | phone report `radio_started` | unique per message |
| `sending` → `sent` | sent-intent OK (all parts) | per-part aggregate |
| `sending` → `delivered` | delivery-intent OK | may skip `sent`? NO — record both if arrive out of order (see FLOW.delivery-report) |
| `sending` → `failed` | sent-intent error (terminal codes) | radio errors classified |
| `sending` → `unknown` | report timeout 10 min | late report may revive to sent/delivered/failed |
| `pending/claimed` → `cancelled` | DELETE | only pre-radio states; else 409 |

6. **Idempotency**: `Idempotency-Key` header REQUIRED on send (`ERR.validation` if absent) [PROPOSED stricter than TextBee optional]; unique `(account_id,key)`, fingerprint=SHA-256(method+path+canonical body); same key+different body→422; in-flight→409; retained until message terminal + 7d. Phone-side marker is second layer (at-most-once radio).
7. **Pacing**: per-device token bucket `sms_per_minute` (default 30/min [PROPOSED], configurable); claim returns ≤ pacing allowance; bulk = N messages with per-recipient rows.
8. **Events**: every transition → `DB.message_events` + `WS.evt-message` + webhook event enqueue.
9. **Rules**: R-MSG-001 never re-claim a `sending` message; R-MSG-002 `unknown` never auto-resends; R-MSG-003 every transition logged.
10. **Edge cases**: duplicate/late reports (idempotent by state guard); delivery before sent report; multi-part partial failure (majority rule: any terminal part-error ⇒ failed with part detail, all-OK ⇒ sent); device revoked mid-flight.
11. **Tests**: state-machine table tests with fake clock; idempotency replay/conflict; claim race (two phones, one message); pacing window.
12. **Rebuild notes**: implement state machine as pure transition function first (TDD), then SQL adapters.
13. **Decisions**: ADR-002. **Source map**: httpSMS lifecycle [CODE], TextBee marker/idempotency [CODE], capcom6 unique ext-id [CODE].
