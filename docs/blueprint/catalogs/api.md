# Catalog: REST API

SHA: n/a (greenfield) · Generated from UNIT.protocol schemas; keep in sync (script in rebuild).

| ID | Route | Auth | Scope/actor |
|---|---|---|---|
| `API.healthz` | GET /healthz | none | — |
| `API.openapi` | GET /openapi.json | none | generated from schemas |
| `API.send-message` | POST /v1/messages | API key | sms:send (Idempotency-Key REQUIRED) |
| `API.bulk-send` | POST /v1/messages/bulk | API key | sms:send |
| `API.list-messages` | GET /v1/messages?state&device_id&from&to&page | API key/session | sms:read |
| `API.get-message` | GET /v1/messages/:id | API key/session | sms:read |
| `API.cancel-message` | DELETE /v1/messages/:id | API key/session | sms:send |
| `API.list-devices` | GET /v1/devices | API key/session | devices:read |
| `API.get-device` | GET /v1/devices/:id | API key/session | devices:read |
| `API.create-pairing` | POST /v1/pairings | session/admin key | admin |
| `API.poll-pairing` | GET /v1/pairings/:id | session/admin | admin |
| `API.complete-pairing` | POST /v1/pairings/:id/complete | pairing secret (one-time) | phone |
| `API.revoke-device` | DELETE /v1/devices/:id | session/admin | admin |
| `API.rotate-device-credential` | POST /v1/devices/:id/rotate-credential | session/admin | admin |
| `API.create-key` | POST /v1/api-keys {scopes} | session/admin | admin |
| `API.list-keys` | GET /v1/api-keys | session/admin | admin |
| `API.revoke-key` | DELETE /v1/api-keys/:id | session/admin | admin |
| `API.create-webhook` | POST /v1/webhooks | session/admin | webhooks:manage |
| `API.list-webhooks` | GET /v1/webhooks | session/admin | webhooks:manage |
| `API.update-webhook` | PATCH /v1/webhooks/:id | session/admin | webhooks:manage |
| `API.delete-webhook` | DELETE /v1/webhooks/:id | session/admin | webhooks:manage |
| `API.list-webhook-deliveries` | GET /v1/webhooks/:id/deliveries | session/admin | webhooks:manage (items exclude payload) |
| `API.device-claim` | POST /v1/device/messages/claim | device credential | phone |
| `API.device-report` | POST /v1/device/messages/:id/report | device credential | phone |
| `API.device-heartbeat` | POST /v1/device/heartbeat | device credential | phone |
| `API.device-inbound` | POST /v1/device/inbound | device credential | phone |

| `API.auth-login` | POST /v1/auth/login {password} | none (rate-limited) | session cookie (wire.md) |
| `API.auth-logout` | POST /v1/auth/logout | session | clears cookie |
| `API.device-rotate` | POST /v1/device/rotate-credential | device credential | phone self-rotate (wire.md) |

WS endpoint: GET /v1/device/ws (phone) and /v1/events/ws (dashboard) — topics in ws-events.md. Full request/response contracts: wire.md.
