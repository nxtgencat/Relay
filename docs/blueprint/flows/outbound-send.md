# FLOW.outbound-send (+ claim)

SHA: n/a (greenfield) · Entry points: `EP.rest-send`, `EP.rest-read`, `EP.ws-claim`, `EP.workmanager` · Concern: CC-01, CC-02

`EP.rest-read` (GET /v1/messages/:id) is the client's polling view of this same state machine — reads never mutate; dashboard live feed mirrors it via WS.

```mermaid
sequenceDiagram
  participant C as API client
  participant S as Server (UNIT.server-messages)
  participant DB as SQLite
  participant P as Phone (connection+telephony)
  C->>S: POST /v1/messages + Idempotency-Key
  S->>DB: tx insert pending + idempotency row (fingerprint)
  alt replay same key/body
    S-->>C: 200 original message
  else same key diff body
    S-->>C: 422 ERR.idempotency-conflict
  end
  S->>P: WS messages.available (doorbell only)
  P->>S: POST /v1/device/messages/claim
  S->>DB: atomic pending→claimed RETURNING (lease)
  S-->>P: claimed messages[]
  P->>P: marker tx COMMIT (radio_attempted)
  P->>P: SmsManager send (per-SIM)
  P->>S: report radio_started
  Note over P,S: sent/delivered in FLOW.delivery-report
```

Happy path: as above → `sent` → `delivered`. Failure: phone offline → server lease expiry returns to `pending` (attempts+1, doorbell again); TTL exhausted → `expired`+webhook. Duplicate claim race: atomic update, second phone gets empty. Idempotency tests G/W/T in testing/strategy.md.
